package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.cluster.maintenance.NativeLease
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ClusterPhasesTest {
    @Test fun recordedPhasesKeepExecutionAndCurrentHostSeparate() = temporary { state ->
        receipt(state, "executing", "Executing", "worker")
        receipt(state, "collecting", "Collecting", "local")
        receipt(state, "synchronizing", "Synchronizing", "local")
        val jobs = reader(state).jobs(since = 0).jobs.associateBy { it.id }
        assertEquals("Executing", jobs.getValue("executing").phase)
        assertEquals("worker", jobs.getValue("executing").phaseHost)
        assertEquals("local", jobs.getValue("collecting").phaseHost)
        assertEquals("local", jobs.getValue("synchronizing").phaseHost)
        jobs.values.forEach { assertEquals("worker", it.executionHost); assertEquals("Running", it.state) }
    }

    @Test fun pendingPublicationProvesLocalPhaseAndFinishedOverridesAnOlderPhase() = temporary { state ->
        receipt(state, "publishing", extra = mapOf("pending_publications" to buildJsonArray {}))
        receipt(state, "finished", "Publishing", "local", finished = true)
        receipt(state, "cancelled", "Finished", "worker", finished = true,
            extra = mapOf("cancelled" to kotlinx.serialization.json.JsonPrimitive(true), "exit_code" to kotlinx.serialization.json.JsonPrimitive(130)))
        val jobs = reader(state).jobs(since = 0).jobs.associateBy { it.id }
        val publishing = jobs.getValue("publishing")
        assertEquals("Publishing", publishing.state)
        assertEquals("Publishing", publishing.phase)
        assertEquals("worker", publishing.executionHost)
        assertEquals("local", publishing.phaseHost)
        assertNull(publishing.blocker)
        assertEquals("Finished", jobs.getValue("finished").phase)
        assertNull(jobs.getValue("finished").phaseHost)
        assertEquals("Cancelled", jobs.getValue("cancelled").state)
        assertEquals("Finished", jobs.getValue("cancelled").phase)
        assertEquals(130, jobs.getValue("cancelled").exitCode)
        assertNull(jobs.getValue("cancelled").phaseHost)
    }

    @Test fun legacyRunningReceiptDoesNotGuessExecutionOrCollectionPhase() = temporary { state ->
        receipt(state, "legacy")
        receipt(state, "unknown-phase", "Arbitrary phase", "local")
        reader(state).jobs(since = 0).jobs.forEach {
            assertEquals("Running", it.phase)
            assertEquals("worker", it.executionHost)
            assertNull(it.phaseHost)
        }
    }

    @Test fun publishingDoesNotClaimABuildSlotWhileExecutionDoes() = temporary { state ->
        Files.writeString(state.resolve("config.json"), """{"host":"worker","remote_root":"/worker/dev","worker_slots":2}""")
        receipt(state, "publish", extra = mapOf("pending_publications" to buildJsonArray {}))
        receipt(state, "execute", "Executing", "worker", slot = 1)
        NativeLease.tryAcquire(state.resolve("worker-gradle.lock"))!!.use {
            NativeLease.tryAcquire(state.resolve("worker-slot-1.lock"))!!.use {
                val slots = reader(state).status().slots.filter { it.host == "worker" }
                assertNull(slots.first { it.index == 0 }.job)
                assertEquals("execute", slots.first { it.index == 1 }.job)
            }
        }
    }

    @Test fun buildHoldsRequireLiveOwnershipAndEndBeforePublication() = temporary { state ->
        receipt(state, "worker", "Executing", "worker", slot = 1)
        receipt(state, "pending", "Queued")
        receipt(state, "publishing", "Publishing")
        receipt(state, "finished", finished = true)
        receipt(state, "local", "Executing", extra = mapOf("worker" to kotlinx.serialization.json.JsonPrimitive("local")))
        receipt(state, "unrouted", "Synchronizing", extra = mapOf("worker" to kotlinx.serialization.json.JsonPrimitive("Unknown")))
        receipt(state, "reused", "Executing", extra = mapOf("owner" to buildJsonObject { put("pid", 11); put("started", "old process") }))
        Files.writeString(state.resolve("local-gradle.lock.holder.json"), """{"pid":11,"since":105,"runId":"direct"}""")
        val reader = reader(state)
        assertEquals(setOf("worker", "local", "unrouted"), reader.gradleBuildHolds().map { it.id }.toSet())
        NativeLease.tryAcquire(state.resolve("local-gradle.lock"))!!.use {
            val holds = reader.gradleBuildHolds().associateBy { it.id }
            assertEquals(setOf("worker", "local", "unrouted", "direct"), holds.keys)
            assertEquals("local", holds.getValue("direct").host)
            assertEquals(1, holds.getValue("worker").slot)
            assertNull(holds.getValue("unrouted").slot)
        }
        assertEquals(setOf("worker", "local", "unrouted"), reader.gradleBuildHolds().map { it.id }.toSet())
    }

    @Test fun queueExposesOnlyTheObservedBlockerWithoutInventingAHolder() = temporary { state ->
        val queue = Files.createDirectories(state.resolve("local-gradle.line"))
        val capacity = queue.resolve("01793480000000000000-11-capacity")
        val lease = queue.resolve("01793480000000000001-11-lease")
        Files.writeString(capacity, "aside")
        Files.writeString(lease, "")
        NativeLease.tryAcquire(capacity)!!.use {
            NativeLease.tryAcquire(lease)!!.use {
                val jobs = reader(state).jobs(since = 0).jobs.associateBy { it.id }
                val capacityJob = jobs.getValue(capacity.fileName.toString())
                val leaseJob = jobs.getValue(lease.fileName.toString())
                assertEquals("Queued", capacityJob.phase)
                assertEquals("Capacity", capacityJob.blocker?.kind)
                assertNull(capacityJob.blocker?.host)
                assertEquals("LocalLease", leaseJob.blocker?.kind)
                assertEquals("local", leaseJob.blocker?.host)
                assertNull(leaseJob.blocker?.jobId)
                assertNull(leaseJob.executionHost)
            }
        }
    }

    @Test fun holderMetadataNeedsALiveProcessAndTheSameNativeLock() = temporary { state ->
        val path = state.resolve("local-gradle.lock")
        val mark = state.resolve("local-gradle.lock.holder.json")
        Files.writeString(mark, """{"pid":11,"since":105,"who":"kernel","command":"gradlew :sample:test","folder":"/sample","runId":"r1"}""")
        val reader = reader(state)
        assertNull(reader.gradleLease().slots[0].holder)
        NativeLease.tryAcquire(path)!!.use {
            val observed = reader.gradleLease().slots[0]
            assertEquals("Held", observed.lease.state)
            val holder = assertNotNull(observed.holder)
            assertEquals("kernel", holder.who)
            assertEquals("gradlew :sample:test", holder.command)
            assertEquals("/sample", holder.folder)
            assertEquals(105L, holder.since)
            assertEquals("r1", holder.runId)
            Files.writeString(mark, """{"pid":12,"since":105,"who":"shell"}""")
            assertNull(reader.gradleLease().slots[0].holder)
        }
        assertNull(reader.gradleLease().slots[0].holder)
    }

    @Test fun linkedWorktreesSeeTheSharedLeaseState() = temporary { root ->
        val primary = Files.createDirectories(root.resolve("main/.git/worktrees/linked"))
        val linked = Files.createDirectories(root.resolve("trees/linked"))
        val shared = Files.createDirectories(root.resolve("other/.remote-dev"))
        Files.writeString(shared.resolve("config.json"), "{}")
        Files.writeString(primary.resolve("commondir"), "../..\n")
        Files.writeString(linked.resolve(".git"), "gitdir: ${linked.relativize(primary)}\n")
        assertEquals(shared, ClusterLocations.state(linked))
        val local = Files.createDirectories(linked.resolve(".remote-dev"))
        Files.writeString(local.resolve("config.json"), "{}")
        assertEquals(local, ClusterLocations.state(linked))
    }

    private fun reader(state: Path) = ClusterReader(state,
        HostProbe(ClusterCommands { _, _ -> CommandResult(0, "hw.ncpu: 14") }),
        alive = { it == 11L }, processStart = { "fixture start" }, truthOverride = "Fixture")

    private fun receipt(state: Path, id: String, phase: String? = null, phaseHost: String? = null,
        slot: Int = 0, finished: Boolean = false, extra: Map<String, JsonElement> = emptyMap()) {
        val logs = Files.createDirectories(state.resolve("logs"))
        Files.writeString(logs.resolve("$id.json"), buildJsonObject {
            put("run_id", id); put("project", "sample"); put("worker", "worker"); put("worker_slot", slot)
            put("started", "2026-11-05T10:00:00Z")
            put("owner", buildJsonObject { put("pid", 11); put("started", "fixture start") })
            if (phase != null) put("phase", phase)
            if (phaseHost != null) put("phase_host", phaseHost)
            if (finished) { put("finished", "2026-11-05T10:01:00Z"); put("exit_code", 0) }
            extra.forEach { (key, value) -> put(key, value) }
        }.toString())
    }

    private inline fun temporary(block: (Path) -> Unit) {
        val state = Files.createTempDirectory("cluster-phases-").toRealPath()
        try { block(state) } finally { state.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir"))) }
    }
}
