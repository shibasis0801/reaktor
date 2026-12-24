package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

class ClusterStatusDeadlineTest {
    @Test fun concurrentRuntimesShareAReadAndReuseItsRecentAnswer() = temporary { state ->
        val calls = AtomicInteger()
        val bothStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val reader = ClusterReader(state, HostProbe(ClusterCommands { command, _ ->
            if (calls.incrementAndGet() == 2) bothStarted.complete(Unit)
            check(release.await(5, SECONDS))
            capacity(if (command.first() == "ssh") 8 else 14)
        }))
        ClusterRuntime(reader).use { first ->
            ClusterRuntime(reader).use { other ->
                runBlocking {
                    val firstRead = async { first.api.status(Unit) }
                    try {
                        withTimeout(4_000) { bothStarted.await() }
                        val sameRead = async(start = CoroutineStart.UNDISPATCHED) { other.api.status(Unit) }
                        assertFalse(sameRead.isCompleted)
                        release.countDown()
                        assertEquals(firstRead.await(), sameRead.await())
                        assertEquals(firstRead.await(), other.api.status(Unit))
                        assertEquals(2, calls.get())
                    } finally {
                        release.countDown()
                    }
                }
            }
        }
    }

    @Test fun aHangingMachineReturnsItsLastGoodValuesAsStale() = temporary { state ->
        val clock = AtomicLong(1)
        val hanging = AtomicBoolean()
        val interrupted = AtomicBoolean()
        val reader = ClusterReader(state, HostProbe(ClusterCommands { command, _ ->
            if (command.first() == "ssh" && hanging.get()) {
                try {
                    Thread.sleep(60_000)
                } catch (failure: InterruptedException) {
                    interrupted.set(true)
                    throw failure
                }
            }
            capacity(if (command.first() == "ssh") 8 else 14)
        }, clock::get), clock::get)
        val previous = reader.status().worker()
        assertEquals("Live", previous.truth)
        hanging.set(true)
        clock.set(2)
        ClusterRuntime(reader).use { runtime -> runBlocking {
            delay(3_100)
            val started = TimeSource.Monotonic.markNow()
            val status = withTimeout(14_000) { runtime.api.status(Unit) }
            val stale = status.worker()
            assertTrue(started.elapsedNow() < Link.DefaultDeadline)
            assertTrue(interrupted.get())
            assertEquals("Live", status.hosts.first().truth)
            assertEquals("Partial", status.truth)
            assertEquals("Capacity probe timed out", stale.problem)
            assertEquals("Stale", stale.truth)
            assertEquals(previous.observedAt, stale.observedAt)
            assertEquals(previous.capacity, stale.capacity)
            assertEquals("Stale", stale.processes?.truth)
            assertEquals(previous.processes?.processes, stale.processes?.processes)
        } }
    }

    @Test fun aStalledStatusReadFinishesBeforeTheServiceDeadline() = temporary { state ->
        val stopped = AtomicInteger()
        val reader = ClusterReader(state, HostProbe(ClusterCommands { _, _ ->
            try {
                Thread.sleep(60_000)
                error("The probe was allowed to finish after its deadline")
            } finally {
                stopped.incrementAndGet()
            }
        }), inspect = {
            Thread.sleep(60_000)
            error("The lease scan was allowed to finish after its deadline")
        })
        ClusterRuntime(reader).use { first ->
            ClusterRuntime(reader).use { other ->
                runBlocking {
                    val started = TimeSource.Monotonic.markNow()
                    val status = withTimeout(17_000) {
                        val waiting = async { first.api.status(Unit) }
                        val sharing = async { other.api.status(Unit) }
                        waiting.await().also { assertEquals(it, sharing.await()) }
                    }
                    assertTrue(started.elapsedNow() < Link.DefaultDeadline)
                    assertEquals(2, stopped.get())
                    assertEquals("Unknown", status.truth)
                    assertEquals(listOf("Cluster status refresh timed out"), status.problems)
                }
            }
        }
    }

    @Test fun aRecoveredMachineReplacesStaleValuesWithFreshOnes() = temporary { state ->
        val clock = AtomicLong(1)
        val workerCores = AtomicInteger(8)
        val reader = ClusterReader(state, HostProbe(ClusterCommands { command, _ ->
            when {
                command.first() != "ssh" -> capacity(14)
                workerCores.get() == 0 -> CommandResult(124, "Probe timed out")
                else -> capacity(workerCores.get())
            }
        }, clock::get), clock::get)
        assertEquals(8, reader.status().worker().capacity?.cores)
        workerCores.set(0)
        assertEquals("Stale", reader.status().worker().truth)
        workerCores.set(10)
        clock.set(3)
        ClusterRuntime(reader).use { runtime -> runBlocking {
            assertEquals("Stale", runtime.api.status(Unit).worker().truth)
            delay(3_100)
            val fresh = runtime.api.status(Unit).worker()
            assertEquals("Live", fresh.truth)
            assertEquals(3L, fresh.observedAt)
            assertEquals(10, fresh.capacity?.cores)
            assertEquals("Live", fresh.processes?.truth)
        } }
    }

    @Test fun cancellingAProbeStopsItsOwnedProcessTree() = temporary { state ->
        val pids = state.resolve("probe-pids")
        val program = """
            sleep 60 &
            child=${'$'}!
            printf '%s %s\n' "${'$'}${'$'}" "${'$'}child" > "${'$'}1"
            wait "${'$'}child"
        """.trimIndent()
        runBlocking {
            val running = async {
                runInterruptible(Dispatchers.IO) {
                    SystemClusterCommands.runProbe(listOf("/bin/sh", "-c", program, "probe", pids.toString()), 20)
                }
            }
            val processes = withTimeout(5_000) {
                while (!Files.exists(pids) || Files.size(pids) == 0L) delay(20)
                Files.readString(pids).trim().split(" ").map { ProcessHandle.of(it.toLong()).orElseThrow() }
            }
            try {
                assertEquals(2, processes.size)
                running.cancelAndJoin()
                withTimeout(5_000) { while (processes.any(ProcessHandle::isAlive)) delay(20) }
            } finally {
                processes.filter(ProcessHandle::isAlive).forEach { it.destroyForcibly() }
            }
        }
    }

    private fun ClusterStatus.worker(): Host = hosts.single { it.ssh != null }

    private fun capacity(cores: Int) = CommandResult(0, """
        hw.ncpu: $cores
        hw.memsize: 17179869184
        kern.memorystatus_vm_pressure_level: 1
        vm.swapusage: total = 1024.00M used = 0.00M
        vm.loadavg: { 1.0 2.0 3.0 }
        Mach Virtual Memory Statistics: (page size of 16384 bytes)
        Pages occupied by compressor: 12.
        CPU usage: 2.0% user, 3.0% sys, 95.0% idle
        System-wide memory free percentage: 56%
        /dev/disk 100000 40000 60000
        REAKTOR_PROCESSES
        123 1.0 2048 /usr/bin/java
    """.trimIndent())

    private inline fun temporary(block: (Path) -> Unit) {
        val folder = Files.createTempDirectory("cluster-status-deadline-")
        try {
            Files.writeString(folder.resolve("config.json"), """{"host":"worker"}""")
            block(folder)
        } finally {
            folder.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
