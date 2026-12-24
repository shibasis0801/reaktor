package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.cluster.maintenance.NativeLease
import dev.shibasis.reaktor.graph.core.shape
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClusterStatusTest {
    private val at = 1_793_480_000_000L
    private val output = """
        hw.ncpu: 14
        hw.memsize: 51539607552
        kern.memorystatus_vm_pressure_level: 1
        vm.swapusage: total = 1024.00M used = 128.00M free = 896.00M
        vm.loadavg: { 2.50 3.00 4.00 }
        Mach Virtual Memory Statistics: (page size of 16384 bytes)
        Pages occupied by compressor: 1024.
        System-wide memory free percentage: 55%
        CPU usage: 10.0% user, 5.0% sys, 85.0% idle
        CPU usage: 5.0% user, 2.0% sys, 93.0% idle
        Filesystem 1024-blocks Used Available Capacity Mounted on
        /dev/disk3s5 100000000 40000000 60000000 40% /System/Volumes/Data
    """.trimIndent()

    @Test fun capacityUsesTheLastCpuSampleAndBytes() {
        val host = HostProbe.parse("local", null, listOf("build"), output, at)
        assertEquals("Live", host.truth)
        assertEquals(14, host.capacity?.cores)
        assertEquals(93.0, host.capacity?.cpuIdlePercent)
        assertEquals(16_777_216L, host.capacity?.compressedBytes)
        assertEquals(134_217_728L, host.capacity?.swapBytes)
        assertEquals(61_440_000_000L, host.capacity?.diskFreeBytes)
        assertEquals(2.5, host.capacity?.load)
    }

    @Test fun reaktorProcessesKeepTheirRoleWhetherOrNotTheyAreBusy() {
        val probed = output + """

            REAKTOR_ROLES
              4100  51.0 5000000 hangar-host java
              4200   0.0  300000 kotlin-daemon java
              4300   0.1   30000 mcp-relay java
              4400   0.0   20000 tooling:remote-dev Python
            not a role row

            REAKTOR_PROCESSES
              4100  51.0 5000000 /Applications/Hangar.app/Contents/runtime/Contents/Home/bin/java
              900   12.0  400000 /Applications/Google Chrome.app/Contents/MacOS/Google Chrome
        """.trimIndent()
        val host = HostProbe.parse("local", null, listOf("build"), probed, at)
        assertEquals(14, host.capacity?.cores)
        val processes = requireNotNull(host.processes).processes
        assertEquals(listOf(4100L, 900L, 4200L, 4300L, 4400L), processes.map { it.pid })
        assertEquals(listOf("Hangar host", null, "Kotlin daemon", "MCP relay", "Build router"), processes.map { it.roleLabel })
        assertEquals(300_000L * 1024, processes.single { it.pid == 4200L }.memoryBytes)
        assertEquals("Live", host.processes?.truth)
    }

    @Test fun unreachableAndIncompleteHostsNeverInventCapacity() {
        val failed = HostProbe(ClusterCommands { _, _ -> CommandResult(255, "unavailable") }, { at }).read("worker", "worker")
        assertEquals("Failed", failed.truth)
        assertNull(failed.capacity)
        val partial = HostProbe.parse("local", null, listOf("build"), "hw.ncpu: 14", at)
        assertEquals("Partial", partial.truth)
        assertNull(partial.capacity?.memoryBytes)
    }

    @Test fun statusUsesActualLeasesAndConfiguredSlotsWithoutMutatingThem() = temporary { root ->
        config(root)
        storage(root)
        val path = root.resolve("worker-slot-1.lock")
        NativeLease.tryAcquire(path)!!.use {
            val before = Files.getLastModifiedTime(path)
            val reader = reader(root)
            val status = reader.status()
            assertEquals(2, status.hosts.size)
            assertEquals(3, status.slots.size)
            assertEquals(listOf("Free", "Free", "Held"), status.slots.map { it.lease.state })
            assertEquals(listOf(6, 10, 6), status.slots.map { it.workers })
            assertEquals("/worker/dev/.remote-dev/slots/job-1", status.slots.last().tree)
            assertEquals(before, Files.getLastModifiedTime(path))
            assertEquals("Fixture", status.truth)
        }
        assertEquals("Free", NativeLease.inspect(path).state)
    }

    @Test fun localSlotUsesConfiguredWorkerCapacity() = temporary { root ->
        Files.writeString(root.resolve("config.json"), """{"host":"worker","worker_slots":1,"local_max_workers":12}""")
        assertEquals(12, reader(root).status().slots.first { it.host == "local" }.workers)
    }

    @Test fun publicationReceiptsRemainActiveUntilFinishedAndOutliveTheHistoryWindow() = temporary { root ->
        for (id in listOf("publications", "xcode", "finished", "dead-owner")) {
            receipt(root, id, pid = if (id == "dead-owner") 13 else 11, exit = 0)
            val path = root.resolve("logs/$id.json")
            val original = Json.parseToJsonElement(Files.readString(path)) as kotlinx.serialization.json.JsonObject
            Files.writeString(path, buildJsonObject {
                original.forEach { (key, value) -> if (key != "finished" || id == "finished") put(key, value) }
                if (id == "xcode") put("pending_xcode", true)
                else put("pending_publications", buildJsonArray {})
            }.toString())
        }
        val jobs = reader(root).jobs(since = at + 1)
        assertEquals(setOf("publications", "xcode"), jobs.jobs.map { it.id }.toSet())
        assertTrue(jobs.jobs.all { it.state == "Publishing" && it.exitCode == 0 })
        val states = reader(root).jobs(since = 0).jobs.associate { it.id to it.state }
        assertEquals("Finished", states["finished"])
        assertEquals("Abandoned", states["dead-owner"])
    }

    @Test fun jobsKeepGradleOptionValuesAndExcludedTasksOutOfTaskTitles() = temporary { root ->
        val cases = listOf(
            listOf(":reaktorDesktop:windowTest", "--tests", "build.reaktor.workbench.cloud.ClusterDevicesWindowTest",
                "-x", ":reaktorDesktop:hangarFlows", "-x", ":reaktorDesktop:test") to listOf(":reaktorDesktop:windowTest"),
            listOf(":sample:test", "--tests", ":not:a:task", "--tests", "fixture.OtherTest", ":sample:check")
                to listOf(":sample:test", ":sample:check"),
            listOf("--exclude-task", ":sample:excluded", "check", "-x", ":sample:test") to listOf("check"),
            listOf(":sample:test", "--tests=fixture.OneTest", "--exclude-task=:sample:excluded", ":sample:check")
                to listOf(":sample:test", ":sample:check"),
            listOf("--tests", "fixture.OneTest", ":sample:test", "--tests", "fixture.TwoTest") to listOf(":sample:test"),
            listOf(":sample:test", "--exclude-task") to listOf(":sample:test")
        )
        cases.forEachIndexed { index, (arguments, expected) ->
            val id = "args-$index"
            receipt(root, id, exit = 0, tasks = arguments)
            val path = root.resolve("logs/$id.json")
            val source = Files.readString(path)
            assertEquals(expected, reader(root).jobs(since = 0).jobs.single { it.id == id }.tasks, arguments.toString())
            assertEquals(source, Files.readString(path))
        }
    }

    @Test fun receiptsDistinguishRunningFinishedAbandonedAndUnknownOwners() = temporary { root ->
        receipt(root, "20261101-0400-running", pid = 11)
        receipt(root, "20261101-0300-finished", pid = 12, exit = 1)
        receipt(root, "20261101-0200-abandoned", pid = 13)
        receipt(root, "20261101-0100-unknown")
        val jobs = reader(root).jobs(since = 0)
        assertEquals(listOf("Running", "Finished", "Abandoned", "Unknown"), jobs.jobs.map { it.state })
        assertTrue(jobs.jobs.all { it.requester.seat == null && it.requester.planItem == null })
        assertEquals(1, jobs.jobs[1].exitCode)
        assertEquals("Fixture", jobs.truth)
        assertEquals(2, reader(root).jobs(2, since = 0).jobs.size)
        assertTrue(reader(root).jobs(2, since = 0).problems.any { it.startsWith("Job page truncated") })
    }

    @Test fun waitingTicketsRequireBothLivePidAndHeldFlock() = temporary { root ->
        val line = Files.createDirectories(root.resolve("local-gradle.line"))
        val held = line.resolve("01793480000000000000-11-abc")
        val abandoned = line.resolve("01793480000000000001-13-def")
        val unlocked = line.resolve("01793480000000000002-11-ghi")
        Files.writeString(held, "aside")
        Files.writeString(abandoned, "")
        Files.writeString(unlocked, "")
        NativeLease.tryAcquire(held)!!.use {
            NativeLease.tryAcquire(abandoned)!!.use {
                val status = reader(root).status()
                assertEquals(1, status.queue.size)
                assertTrue(status.queue.single().reason.startsWith("Waiting for available host capacity"))
                assertEquals(at, status.queue.single().queuedAt)
                assertEquals("Queued", reader(root).jobs(since = 0).jobs.single().state)
            }
        }
        assertEquals(3L, Files.list(line).use { it.count() })
    }

    @Test fun waitingMetadataKeepsProjectTasksAndQueueTime() = temporary { root ->
        val line = Files.createDirectories(root.resolve("local-gradle.line"))
        val ticket = line.resolve("01793480000000000000-11-abc")
        Files.writeString(ticket, """{"project":"sample","tasks":[":sample:test"],"aside":false}""")
        NativeLease.tryAcquire(ticket)!!.use {
            val waiter = reader(root).status().queue.single()
            assertEquals("sample", waiter.project)
            assertEquals(listOf(":sample:test"), waiter.tasks)
            assertEquals(at, waiter.queuedAt)
            val job = reader(root).jobs(since = 0).jobs.single()
            assertEquals("sample", job.project)
            assertEquals(listOf(":sample:test"), job.tasks)
            assertEquals("Queued", job.state)
        }
    }

    @Test fun legacyAndInvalidWaitingMetadataRemainQualified() = temporary { root ->
        val line = Files.createDirectories(root.resolve("local-gradle.line"))
        val ticket = line.resolve("01793480000000000000-11-abc")
        for (text in listOf("", "invalid", "x".repeat(32_769), """{"project":"","tasks":"invalid"}""")) {
            Files.writeString(ticket, text)
            NativeLease.tryAcquire(ticket)!!.use {
                val waiter = reader(root).status().queue.single()
                assertEquals(null, waiter.project)
                assertEquals(emptyList(), waiter.tasks)
                assertEquals("Unknown", reader(root).jobs(since = 0).jobs.single().project)
            }
        }
    }

    @Test fun aPublicationNobodyOwnsIsAbandonedAndLeavesTheActiveList() = temporary { root ->
        for ((id, pid) in listOf("ownerless" to null, "reused" to 11)) {
            receipt(root, id, pid = pid)
            val path = root.resolve("logs/$id.json")
            val original = Json.parseToJsonElement(Files.readString(path)) as kotlinx.serialization.json.JsonObject
            Files.writeString(path, buildJsonObject {
                original.forEach { (key, value) -> put(key, value) }
                put("pending_publications", buildJsonArray {})
            }.toString())
        }
        val anotherProcess = ClusterReader(root, now = { at }, alive = { true }, processStart = { "a different process" }, truthOverride = "Fixture")
        assertEquals(mapOf("ownerless" to "Abandoned", "reused" to "Abandoned"), anotherProcess.jobs(since = 0).jobs.associate { it.id to it.state })
        assertEquals(emptyList(), anotherProcess.jobs(since = at + 1).jobs.map { it.id })
        assertEquals(mapOf("ownerless" to "Abandoned", "reused" to "Publishing"), reader(root).jobs(since = 0).jobs.associate { it.id to it.state })
    }

    @Test fun aReusedPidDoesNotMakeAnOldReceiptRunning() = temporary { root ->
        receipt(root, "reused", pid = 11)
        val reader = ClusterReader(root, now = { at }, alive = { true }, processStart = { "a different process" }, truthOverride = "Fixture")
        assertEquals("Abandoned", reader.jobs(since = 0).jobs.single().state)
    }

    @Test fun aFinishedReceiptWithoutAFinishTimestampCannotOwnABusySlot() = temporary { root ->
        config(root)
        receipt(root, "finished", pid = 11, exit = 0)
        val path = root.resolve("logs/finished.json")
        val original = Json.parseToJsonElement(Files.readString(path)) as kotlinx.serialization.json.JsonObject
        Files.writeString(path, kotlinx.serialization.json.JsonObject(original - "finished").toString())
        NativeLease.tryAcquire(root.resolve("worker-slot-1.lock"))!!.use {
            val slot = reader(root).status().slots.last()
            assertNull(slot.job)
            assertEquals("Held", slot.lease.state)
            assertTrue(reader(root).jobs(since = 0).jobs.none { it.id.startsWith("lease:") })
            assertEquals("Finished", reader(root).jobs(since = 0).jobs.first { it.id == "finished" }.state)
        }
    }

    @Test fun theSourceBudgetKeepsTheNewestJsonReceiptsInsteadOfDirectoryOrder() = temporary { root ->
        val logs = Files.createDirectories(root.resolve("logs"))
        val old = buildJsonObject { put("started", "2026-10-01T00:00:00Z"); put("exit_code", 0) }.toString()
        repeat(2100) { Files.writeString(logs.resolve("20261001-${it.toString().padStart(5, '0')}.json"), old) }
        receipt(root, "20261101-newest", pid = 11)
        val page = reader(root).jobs()
        assertEquals(listOf("20261101-newest"), page.jobs.map { it.id })
        assertTrue(page.problems.any { it.startsWith("Source page limited") })
    }

    @Test fun malformedAndOversizedSourcesAreQualifiedAndStorageCanBeStale() = temporary { root ->
        config(root)
        storage(root, finished = at - 1_000_000)
        val logs = Files.createDirectories(root.resolve("logs"))
        Files.writeString(logs.resolve("broken.json"), "{")
        Files.writeString(logs.resolve("oversized.json"), " ".repeat(1_048_577))
        val reader = ClusterReader(root, HostProbe(ClusterCommands { _, _ -> CommandResult(0, output) }, { at }), { at })
        val status = reader.status()
        assertEquals("Partial", status.truth)
        assertEquals("Stale", status.storage.truth)
        assertEquals(2, status.problems.count { it.startsWith("Source unreadable") })
        assertEquals(40_000_000_000L, status.storage.budgets.first().limitBytes)
    }

    @Test fun graphHasStableHostAndSlotIdentitiesAndActualHostWires() = temporary { root ->
        config(root)
        storage(root)
        val status = reader(root).status()
        val first = ClusterGraph(status)
        val second = ClusterGraph(status)
        try {
            val a = first.shape()
            val b = second.shape()
            assertEquals(5, a.nodes.size)
            assertEquals(3, a.wires.size)
            assertEquals(a.nodes.map { it.id }.toSet(), b.nodes.map { it.id }.toSet())
            assertTrue(a.wires.all { it.providerPort == "host" && it.consumerPort == "host" })
        } finally { first.close(); second.close() }
    }

    @Test fun nativeFlockAndPythonExcludeEachOtherInBothDirections() = temporary { root ->
        val path = root.resolve("lease.lock")
        val python = ProcessBuilder("python3", "-u", "-c",
            "import fcntl,sys; f=open(sys.argv[1],'a'); fcntl.flock(f,fcntl.LOCK_EX); print('ready',flush=True); sys.stdin.readline()", path.toString()).start()
        try {
            assertEquals("ready", python.inputStream.bufferedReader().readLine())
            assertNull(NativeLease.tryAcquire(path))
            assertEquals("Held", NativeLease.inspect(path).state)
            FileChannel.open(path, StandardOpenOption.WRITE).use { channel -> channel.tryLock()?.use { lock -> assertTrue(lock.isValid) } }
        } finally {
            python.outputStream.close()
            if (!python.waitFor(5, TimeUnit.SECONDS)) python.destroyForcibly()
        }
        NativeLease.tryAcquire(path)!!.use {
            val attempt = ProcessBuilder("python3", "-c", """
                import fcntl,sys
                f=open(sys.argv[1],'a')
                try: fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
                except BlockingIOError: sys.exit(0)
                sys.exit(1)
            """.trimIndent(), path.toString()).start()
            try {
                assertTrue(attempt.waitFor(5, TimeUnit.SECONDS))
                assertEquals(0, attempt.exitValue())
            } finally { if (attempt.isAlive) attempt.destroyForcibly() }
        }
        assertNotNull(NativeLease.tryAcquire(path)).close()
    }

    @Test fun commandCaptureIsBoundedAndTimeoutKillsItsOwnChild() {
        val large = SystemClusterCommands.run(listOf("python3", "-c", "print('x'*200000)"), 5)
        assertEquals(0, large.exitCode)
        assertEquals(65_536, large.output.length)
        val stalled = SystemClusterCommands.run(listOf("python3", "-c", "import time; time.sleep(30)"), 1)
        assertEquals(124, stalled.exitCode)
    }

    private fun reader(root: Path) = ClusterReader(root,
        HostProbe(ClusterCommands { _, _ -> CommandResult(0, output) }, { at }), { at }, { it == 11L }, { "fixture start" }, truthOverride = "Fixture")

    private fun config(root: Path) {
        Files.writeString(root.resolve("config.json"), buildJsonObject {
            put("host", "worker"); put("remote_root", "/worker/dev"); put("worker_slots", 2)
        }.toString())
    }

    private fun storage(root: Path, finished: Long = at) {
        Files.writeString(root.resolve("storage-budget.json"), buildJsonObject {
            put("finished_epoch", finished / 1000); put("free_bytes_after", 50_000_000_000L); put("minimum_free_bytes", 15_000_000_000L)
            for (name in listOf("remote", "tmp")) put(name, buildJsonObject {
                put("limit_bytes", 40_000_000_000L); put("bytes_after", 10_000_000_000L); put("within_limit", true)
            })
        }.toString())
    }

    private fun receipt(root: Path, id: String, pid: Int? = null, exit: Int? = null,
                        tasks: List<String> = listOf(":sample:test")) {
        val logs = Files.createDirectories(root.resolve("logs"))
        Files.writeString(logs.resolve("$id.json"), buildJsonObject {
            put("run_id", id); put("project", "sample"); put("worker", "worker"); put("worker_slot", 1)
            put("started", "2026-10-31T20:00:00Z"); put("queue_seconds", 2)
            put("tasks", buildJsonArray { tasks.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            if (pid != null) put("owner", buildJsonObject { put("pid", pid); put("started", "fixture start") })
            if (exit != null) { put("exit_code", exit); put("finished", "2026-10-31T20:01:00Z") }
        }.toString())
    }

    private inline fun temporary(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("cluster-status-")
        try { block(root) } finally { assertTrue(root.toFile().deleteTreeSafely(within = root.parent.toFile())) }
    }
}
