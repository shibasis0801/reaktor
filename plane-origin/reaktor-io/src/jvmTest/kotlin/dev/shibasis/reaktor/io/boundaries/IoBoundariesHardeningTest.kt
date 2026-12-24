package dev.shibasis.reaktor.io.boundaries

import dev.shibasis.reaktor.io.adapters.DesktopFileAdapter
import dev.shibasis.reaktor.io.archive.ArchiveException
import dev.shibasis.reaktor.io.archive.Deflate
import dev.shibasis.reaktor.io.archive.Inflate
import dev.shibasis.reaktor.io.archive.Zip
import dev.shibasis.reaktor.io.archive.ZipWriter
import dev.shibasis.reaktor.io.files.DurableFiles
import dev.shibasis.reaktor.io.files.PathEscape
import dev.shibasis.reaktor.io.files.Sync
import dev.shibasis.reaktor.io.network.websocket.ExponentialBackoffStrategy
import dev.shibasis.reaktor.io.network.websocket.SocketRefused
import dev.shibasis.reaktor.io.process.ChildProcess
import dev.shibasis.reaktor.io.process.ChildSpec
import dev.shibasis.reaktor.io.process.EnvPolicy
import dev.shibasis.reaktor.io.process.ProcessRunner
import dev.shibasis.reaktor.io.process.ProcessSpec
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.readByteArray
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class IoBoundariesHardeningTest {
    @Test
    fun desktopFileAdapterStreamsCopiesConfinesAndReplacesAtomically(): Unit = runBlocking {
        val root = Files.createTempDirectory("reaktor-io-adapter")
        try {
            val adapter = DesktopFileAdapter(rootDirectory = root.toString())
            val sourcePath = adapter.resolvePath("nested/payload.bin")
            val destPath = adapter.resolvePath("nested/copied.bin")
            val payload = ByteArray(200_000) { (it * 31).toByte() }

            adapter.bufferedSink(sourcePath) { write(payload) }
            adapter.copy(sourcePath, destPath)

            var readBack: ByteArray? = null
            adapter.bufferedSource(destPath) { source -> readBack = source.readByteArray() }
            assertContentEquals(payload, readBack)

            assertFailsWith<IllegalArgumentException> { adapter.resolvePath("../escape.txt") }
            assertFailsWith<IllegalArgumentException> { adapter.resolvePath("/etc/passwd") }
            assertFailsWith<PathEscape> { adapter.resolveConfined("../escape.txt") }

            val outside = Files.createTempFile("reaktor-outside", ".txt")
            try {
                val link = root.resolve("documents/escape-link")
                Files.createSymbolicLink(link, outside)
                assertFailsWith<PathEscape> { adapter.resolveConfined("escape-link") }
            } finally {
                Files.deleteIfExists(outside)
            }
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    @Test
    fun inflateAndZipEnforceStrictSizeAndEntryBounds() {
        val original = "A".repeat(128 * 1024).encodeToByteArray()
        val compressed = Deflate.deflate(original)

        val inflated = Inflate.inflate(compressed, expectedSize = Int.MAX_VALUE, maxSize = 256 * 1024)
        assertContentEquals(original, inflated)

        assertFailsWith<ArchiveException> {
            Inflate.inflate(compressed, maxSize = 4096)
        }

        val archive = ZipWriter()
            .add("a.txt", original)
            .add("b.txt", "small")
            .bytes()
        val zip = Zip(archive, maxEntryBytes = 4096)
        assertFailsWith<ArchiveException> { zip["a.txt"] }
        assertEquals("small", zip["b.txt"]?.decodeToString())

        assertFailsWith<ArchiveException> {
            Zip(archive, maxEntries = 1)
        }
    }

    @Test
    fun reconnectionStrategyStaysBoundedUnderExtremeRefusalsAndValidatesInputs() = runBlocking {
        assertFailsWith<IllegalArgumentException> { ExponentialBackoffStrategy(minDelay = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> {
            ExponentialBackoffStrategy(minDelay = 10.seconds, maxDelay = 2.seconds)
        }
        assertFailsWith<IllegalArgumentException> { ExponentialBackoffStrategy(growFactor = 0.5) }
        assertFailsWith<IllegalArgumentException> { ExponentialBackoffStrategy(growFactor = Double.NaN) }

        val strategy = ExponentialBackoffStrategy(
            minDelay = 100.milliseconds,
            maxDelay = 1.seconds,
            refusalCap = 2.minutes,
        )
        val refusal = SocketRefused(403, IllegalStateException("403 Forbidden"))
        repeat(1_500) {
            assertTrue(strategy.shouldReconnect(refusal))
            assertTrue(strategy.currentDelay.isFinite())
            assertTrue(strategy.currentDelay <= 2.minutes)
        }
        assertEquals(2.minutes, strategy.currentDelay)
    }

    @Test
    fun durableFilesCleansTempFileAndPreservesTargetOnInterruption() {
        val root = Files.createTempDirectory("reaktor-durable-interrupt")
        try {
            val target = root.resolve("state/config.json")
            DurableFiles.replace(target, """{"version":1}""", Sync.FileAndDirectory)

            assertFailsWith<InterruptedIOException> {
                DurableFiles.replaceStream(target, Sync.FileAndDirectory) { out ->
                    out.write("half-written".encodeToByteArray())
                    throw InterruptedIOException("interrupted mid-stream")
                }
            }
            assertTrue(Thread.interrupted(), "Interrupt status must be preserved after InterruptedIOException")
            assertEquals("""{"version":1}""", Files.readString(target))
            assertEquals(listOf(target), Files.list(target.parent).use { it.toList() })
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    @Test
    fun childProcessCancellationTearsDownDescendantTreeAndHandlesBoundedLines() = runBlocking {
        val child = ChildProcess(
            ChildSpec(
                command = listOf("/bin/sh", "-c", "sleep 30 & sleep 30"),
                grace = 400.milliseconds,
            ),
        )
        child.start()
        val descendants = withTimeout(10.seconds) {
            var pids = descendantPids(child.pid)
            while (pids.isEmpty()) {
                delay(25)
                pids = descendantPids(child.pid)
            }
            pids
        }

        val waiter = launch { child.await() }
        delay(50)
        waiter.cancelAndJoin()

        assertFalse(child.isAlive, "Cancelling await() must terminate child")
        withTimeout(10.seconds) {
            while (descendants.any(::isPidAlive)) delay(25)
        }
        assertTrue(descendants.none(::isPidAlive), "Cancelling await() must tear down descendants")

        ChildProcess(
            ChildSpec(
                command = listOf("/bin/sh", "-c", "i=0; while [ \$i -lt 500 ]; do echo line-\$i; i=\$((i+1)); done"),
                maxBufferedLines = 8,
            ),
        ).use { chatty ->
            chatty.start()
            val firstFive = withTimeout(10.seconds) { chatty.lines().take(5).toList() }
            assertEquals((0..4).map { "line-$it" }, firstFive.map { it.text })
            chatty.stop()
        }
    }

    @Test
    fun processRunnerDestroysTreeAndRestoresInterruptFlagWhenInterrupted() {
        val started = CountDownLatch(1)
        val interruptedCaught = AtomicBoolean(false)
        val flagPreserved = AtomicBoolean(false)
        val pidFile = Files.createTempFile("reaktor-proc-pid", ".txt")
        val failure = AtomicReference<Throwable?>()
        try {
            val worker = Thread {
                runCatching {
                    started.countDown()
                    ProcessRunner.run(
                        ProcessSpec(
                            command = listOf(
                                "/bin/sh",
                                "-c",
                                "sleep 30 & echo \$! > '${pidFile.toAbsolutePath()}'; wait",
                            ),
                            env = EnvPolicy.Minimal,
                            timeout = 30.seconds,
                            grace = 300.milliseconds,
                        ),
                    )
                }.onFailure { err ->
                    if (err is InterruptedException) {
                        interruptedCaught.set(true)
                        flagPreserved.set(Thread.currentThread().isInterrupted)
                    } else {
                        failure.set(err)
                    }
                }
            }
            worker.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val childPid = awaitPidFile(pidFile)

            worker.interrupt()
            worker.join(10_000L)

            assertEquals(null, failure.get())
            assertTrue(interruptedCaught.get(), "InterruptedException should propagate")
            assertTrue(flagPreserved.get(), "Thread interrupt flag must be restored")
            awaitPidExit(childPid)
            assertFalse(isPidAlive(childPid), "Descendant process must be torn down on interruption")
        } finally {
            Files.deleteIfExists(pidFile)
        }
    }

    private fun awaitPidFile(pidFile: java.nio.file.Path): Long {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            runCatching { Files.readString(pidFile).trim().toLong() }.getOrNull()?.let { return it }
            Thread.yield()
        }
        error("Descendant pid was not written before deadline")
    }

    private fun awaitPidExit(pid: Long) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && isPidAlive(pid)) {
            Thread.yield()
        }
    }

    private fun descendantPids(pid: Long): List<Long> =
        ProcessHandle.of(pid).map { handle -> handle.descendants().map { it.pid() }.toList() }.orElse(emptyList())

    private fun isPidAlive(pid: Long): Boolean =
        ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
}
