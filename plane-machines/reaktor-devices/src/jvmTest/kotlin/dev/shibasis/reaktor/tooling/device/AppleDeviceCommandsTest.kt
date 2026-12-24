package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.tooling.DevelopmentDevice
import dev.shibasis.reaktor.tooling.DeviceTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppleDeviceCommandsTest {
    @Test
    fun sharesEachReadAcrossConcurrentSessions() = runBlocking {
        val reads: List<suspend (AppleDeviceSession) -> Any?> = listOf(
            { it.listProcesses() },
            { it.listApps() },
            { it.bundlePath(App) },
        )
        val expectedResults = listOf(listOf(DeviceProcess(42, Executable)), listOf(App), Bundle)
        for ((read, expected) in reads.zip(expectedResults)) {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val runs = AtomicInteger()
            val commands = AppleDeviceCommands({ argv, _ ->
                runs.incrementAndGet()
                started.complete(Unit)
                finish.await()
                reply(argv)
            })
            val first = session(commands)
            val second = session(commands)
            withTimeout(5_000) {
                val lead = async { read(first) }
                started.await()
                val followers = List(43) { async(start = CoroutineStart.UNDISPATCHED) { read(second) } }
                finish.complete(Unit)
                assertEquals(expected, lead.await())
                assertEquals(List(43) { expected }, followers.awaitAll())
            }
            assertEquals(1, runs.get())
        }
    }

    @Test
    fun cachesSuccessForThreeSecondsPerDeviceAndQuery() = runBlocking {
        val clock = AtomicLong()
        val calls = ConcurrentLinkedQueue<List<String>>()
        val commands = AppleDeviceCommands({ argv, _ -> calls.add(argv); reply(argv) }, nanoTime = clock::get)
        val first = session(commands)
        val other = session(commands, "device-b")
        assertEquals(true, first.running(App))
        assertEquals(listOf(App), first.listApps())
        assertEquals(Bundle, first.bundlePath(OtherApp))
        assertEquals(true, other.running(App))
        assertEquals(6, calls.size)

        clock.set(TimeUnit.SECONDS.toNanos(3) - 1)
        assertEquals(true, first.running(App))
        assertEquals(6, calls.size)
        clock.incrementAndGet()
        assertEquals(true, first.running(App))
        assertEquals(8, calls.size)
    }

    @Test
    fun neverCachesAFailedCommand() = runBlocking {
        val runs = AtomicInteger()
        val commands = AppleDeviceCommands({ argv, _ ->
            reply(argv).copy(succeeded = runs.incrementAndGet() > 1)
        })
        val session = session(commands)
        repeat(3) { assertEquals(listOf(App), session.listApps()) }
        assertEquals(2, runs.get())
    }

    @Test
    fun eachMutationEvictsOnlyItsDeviceAndEveryWriteRuns() = runBlocking {
        val calls = ConcurrentLinkedQueue<List<String>>()
        val commands = AppleDeviceCommands({ argv, _ -> calls.add(argv); reply(argv) }, nanoTime = { 0L })
        val first = session(commands)
        val other = session(commands, "device-b")
        val writes: List<suspend (AppleDeviceSession) -> Unit> = listOf(
            { it.install("App.app") },
            { it.uninstall(App) },
            { it.launch(App, emptyList()) },
            { it.openUrl(App, "sample:screen") },
            { it.terminate(App) },
        )
        suspend fun readAll(session: AppleDeviceSession) {
            assertEquals(listOf(App), session.listApps())
            assertEquals(true, session.running(App))
        }

        readAll(first)
        readAll(other)
        for (write in writes) {
            val before = calls.size
            repeat(2) { write(first) }
            assertEquals(2, calls.drop(before).count { it[3] != "info" })
            val afterWrites = calls.size
            readAll(other)
            assertEquals(afterWrites, calls.size)
            readAll(first)
            assertEquals(afterWrites + 3, calls.size)
        }
    }

    @Test
    fun terminateUsesFreshProcessIds() = runBlocking {
        val pid = AtomicInteger(42)
        val stopped = ConcurrentLinkedQueue<String>()
        val commands = AppleDeviceCommands({ argv, _ ->
            if (argv[4] == "terminate") stopped.add(argv.last())
            reply(argv, pid.get())
        })
        val session = session(commands)
        assertEquals(listOf(DeviceProcess(42, Executable)), session.listProcesses())
        pid.set(57)
        session.terminate(App)
        assertEquals(listOf("57"), stopped.toList())
    }

    @Test
    fun serializesReadsAndWritesOnOneDeviceAndLetsAnotherDeviceProceed() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val runs = AtomicInteger()
        val commands = AppleDeviceCommands({ argv, _ ->
            runs.incrementAndGet()
            if (argv[3] == "install") {
                writing.complete(Unit)
                finish.await()
            }
            reply(argv)
        })
        val first = session(commands)
        val other = session(commands, "device-b")
        first.listApps()
        withTimeout(5_000) {
            val install = async { first.install("App.app") }
            writing.await()
            val apps = async(start = CoroutineStart.UNDISPATCHED) { first.listApps() }
            val processes = async(start = CoroutineStart.UNDISPATCHED) { first.listProcesses() }
            assertEquals(listOf(DeviceProcess(42, Executable)), other.listProcesses())
            assertFalse(apps.isCompleted)
            assertFalse(processes.isCompleted)
            assertEquals(3, runs.get())
            finish.complete(Unit)
            install.await()
            assertEquals(listOf(App), apps.await())
            assertEquals(listOf(DeviceProcess(42, Executable)), processes.await())
            assertEquals(5, runs.get())
        }
    }

    @Test
    fun rejectsWorkThatWaitsTooLongForItsDevice() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val runs = AtomicInteger()
        val commands = AppleDeviceCommands({ argv, _ ->
            runs.incrementAndGet()
            if (argv[4] == "processes") {
                started.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
            reply(argv)
        }, queueWaitMillis = 100)
        val session = session(commands)
        withTimeout(5_000) {
            val first = async { session.listProcesses() }
            started.await()
            val busy = assertFailsWith<IllegalStateException> { session.listApps() }
            assertEquals("Waited 100 ms for another devicectl command to finish. Retry shortly.", busy.message)
            assertEquals(1, runs.get())
            first.cancelAndJoin()
            stopped.await()
            assertEquals(listOf(App), session.listApps())
        }
    }

    @Test
    fun boundsTheDistinctWorkQueueButStillSharesIdenticalWork() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val commands = AppleDeviceCommands({ argv, _ ->
            if (argv[4] == "processes") {
                started.complete(Unit)
                finish.await()
            }
            reply(argv)
        })
        val session = session(commands)
        withTimeout(5_000) {
            val first = async { session.listProcesses() }
            started.await()
            val queued = List(8) { app ->
                async(start = CoroutineStart.UNDISPATCHED) { session.bundlePath("org.example.app$app") }
            }
            val busy = assertFailsWith<IllegalStateException> { session.listApps() }
            assertEquals("The devicectl command queue is full. Retry shortly.", busy.message)
            val follower = async(start = CoroutineStart.UNDISPATCHED) { session.listProcesses() }
            finish.complete(Unit)
            assertEquals(first.await(), follower.await())
            assertEquals(List(8) { Bundle }, queued.awaitAll())
        }
    }

    @Test
    fun aTimedOutCallerLeavesTheSharedCommandForItsOtherWaiter() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val runs = AtomicInteger()
        val commands = AppleDeviceCommands({ argv, _ ->
            runs.incrementAndGet()
            started.complete(Unit)
            finish.await()
            reply(argv)
        })
        val session = session(commands)
        withTimeout(5_000) {
            val kept = async { session.listApps() }
            started.await()
            assertNull(withTimeoutOrNull(30) { session.listApps() })
            finish.complete(Unit)
            assertEquals(listOf(App), kept.await())
            assertEquals(1, runs.get())
        }
    }

    @Test
    fun cancellingTheLastWaiterStopsTheCommandAndReleasesTheSlot() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val runs = AtomicInteger()
        val commands = AppleDeviceCommands({ argv, _ ->
            if (runs.incrementAndGet() == 1) {
                started.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
            reply(argv)
        })
        val session = session(commands)
        withTimeout(5_000) {
            val only = async { session.listApps() }
            started.await()
            only.cancelAndJoin()
            stopped.await()
            assertEquals(listOf(App), session.listApps())
            assertEquals(2, runs.get())
        }
    }

    private fun session(commands: AppleDeviceCommands, id: String = "device-a"): AppleDeviceSession = AppleDeviceSession(
        "fake-xcrun",
        null,
        DevelopmentDevice(id, "Test device", DeviceTransport.Idb, "ready"),
        Json.parseToJsonElement("""{"deviceProperties":{"developerModeStatus":"enabled","ddiServicesAvailable":true},"connectionProperties":{"pairingState":"paired"}}""").jsonObject,
        Json,
        commands,
    )

    private fun reply(argv: List<String>, pid: Int = 42): CommandRunner.JsonResult {
        val payload = when (argv[3] to argv[4]) {
            "info" to "apps" -> """{"apps":[{"bundleIdentifier":"$App","url":"$Bundle"}]}"""
            "info" to "processes" -> """{"runningProcesses":[{"processIdentifier":$pid,"executable":"$Executable"}]}"""
            else -> "{}"
        }
        return CommandRunner.JsonResult("""{"result":$payload}""", true)
    }

    private companion object {
        const val App = "org.example.app"
        const val OtherApp = "org.example.other"
        const val Bundle = "file:///App.app"
        const val Executable = "$Bundle/App"
    }
}
