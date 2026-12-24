package dev.shibasis.reaktor.io.process

import kotlinx.coroutines.flow.Flow
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SupervisorCrashTest {
    @Test
    fun killingTheOwnerReapsTheEntireChildGroup() = killOwner("child")

    @Test
    fun killingTheHostReapsInheritedLibraryLaunches() = killOwner("host")

    @Test
    fun stoppingAndResumingAJobDoesNotLookLikeAnExit() {
        if (!UnixGroup.supported) return
        val command = listOf("/bin/sh", "-c", "(sleep 0.2; kill -CONT $$) & kill -STOP $$; echo resumed")
        val result = ProcessRunner.run(ProcessSpec(command, timeout = 4.seconds))
        assertTrue(result.succeeded, result.stderr)
        assertEquals("resumed", result.stdout.trim())
    }

    @Test
    fun aNormalExitReapsBackgroundWorkAndPreservesStatus() {
        if (!UnixGroup.supported) return
        val result = ProcessRunner.run(ProcessSpec(listOf("/bin/sh", "-c", "sleep 30 & echo $!; exit 7")))
        assertEquals(7, result.exitCode)
        ProcessHandle.of(result.stdout.trim().toLong()).ifPresent { handle ->
            handle.onExit().get(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun pipesAreBinaryTransparentAndReportTheWorkloadPid() {
        if (!UnixGroup.supported) return
        ChildProcess(ChildSpec(listOf("/bin/cat"))).start().use { child ->
            val bytes = ByteArray(256) { it.toByte() }
            child.outputStream.use { it.write(bytes) }
            assertContentEquals(bytes, child.inputStream.readBytes())
            assertTrue(child.waitFor(2, TimeUnit.SECONDS))
        }
        ChildProcess(ChildSpec(listOf("/bin/sh", "-c", "echo $$; read line"))).start().use { child ->
            assertEquals(child.pid, child.inputStream.bufferedReader().readLine().toLong())
            val measured = ProcessTelemetry.descendants().single { it.pid == child.pid }
            assertTrue(checkNotNull(measured.residentBytes) > 0L)
        }
        assertFailsWith<IOException> {
            ChildProcess(ChildSpec(listOf("/no/such/executable"))).start()
        }
    }

    private fun killOwner(mode: String) {
        if (!UnixGroup.supported) return
        val classes = listOf(CrashOwner::class.java, ChildProcess::class.java, Unit::class.java, Flow::class.java)
        val classpath = classes.map { File(it.protectionDomain.codeSource.location.toURI()) }
            .distinct().joinToString(File.pathSeparator)
        val owner = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "--enable-native-access=ALL-UNNAMED",
            "-Xmx64m", "-XX:ActiveProcessorCount=2", "-cp", classpath, CrashOwner::class.java.name, mode,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        var children = emptyList<ProcessHandle>()
        try {
            val ready = CompletableFuture.supplyAsync { owner.inputReader().readLine() }
            assertEquals("ready", ready.get(10, TimeUnit.SECONDS))
            children = owner.descendants().use { it.toList() }
            assertTrue(children.size >= 4, "expected a guardian, two shells and a sleep: $children")
            val exits = CompletableFuture.allOf(*children.map { it.onExit() }.toTypedArray())
            owner.destroyForcibly()
            exits.get(2, TimeUnit.SECONDS)
            assertEquals(emptyList(), children.filter { it.isAlive })
        } finally {
            owner.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
            children.filter { it.isAlive }.forEach { it.destroyForcibly() }
        }
    }
}

/** An isolated JVM so the test can deliver SIGKILL without installing a watch on the test runner. */
private object CrashOwner {
    @JvmStatic
    fun main(args: Array<String>) {
        val command = listOf("/bin/sh", "-c", "/bin/sh -c 'sleep 30 & echo ready; wait' & wait")
        if (args.single() == "host") {
            ChildProcess.superviseHost()
            val library = ProcessBuilder(command).start()
            println(library.inputReader().readLine())
            library.waitFor(30, TimeUnit.SECONDS)
        } else {
            ChildProcess(ChildSpec(command)).start().use { child ->
                println(child.inputStream.bufferedReader().readLine())
                child.waitFor(30, TimeUnit.SECONDS)
            }
        }
    }
}
