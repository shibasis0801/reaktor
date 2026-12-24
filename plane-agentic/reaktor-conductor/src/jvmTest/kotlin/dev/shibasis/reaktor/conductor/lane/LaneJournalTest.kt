package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LaneJournalTest {
    private val handle = RunHandle("b".repeat(64), "/work/project", "run-7", provider = RuntimeKind.Codex)

    private fun running(id: String, surface: PlacementSurface, resuming: Boolean = false): HarnessLane =
        HarnessLane(id, HarnessProvider.Codex, "repo/lane", "o3", surface = surface, resuming = resuming)
            .attachHandle(handle)
            .acquireLease("lease-$id", at = 0)
            .dispatch(at = 1)
            .observe(AgentEvent.Started(AgentId("codex"), ProviderSession(RuntimeKind.Codex, "t-$id")), cursorAt(3), 2)

    private fun cursorAt(sequence: Long) = TranscriptCursor("stream", sequence)

    @Test
    fun aStaleWriterCannotOverwriteALaneAnotherHostMoved() = runTest {
        val journal = LaneJournal(MemoryObjectDatabase())
        val lane = running("lane-a", PlacementSurface.Managed)
        assertTrue(journal.record(null, lane))
        assertFalse(journal.record(null, lane))
        val paused = lane.pause(at = 5)
        assertTrue(journal.record(lane, paused))
        assertFalse(journal.record(lane, lane.complete(at = 6)))
        assertEquals(paused, journal.find("lane-a"))
    }

    @Test
    fun aRestartRejoinsVendorSessionsSettlesHostBoundTurnsAndNeverResendsOne() = runTest {
        val journal = LaneJournal(MemoryObjectDatabase())
        val managed = running("lane-m", PlacementSurface.Managed)
        val desktop = running("lane-d", PlacementSurface.Desktop, resuming = true)
        val shown = running("lane-f", PlacementSurface.Desktop)
        val queued = HarnessLane("lane-q", HarnessProvider.Codex, "repo/lane", "o3").acquireLease("lease-q", at = 0)
        listOf(managed, desktop, shown, queued).forEach { assertTrue(journal.record(null, it)) }

        val plans = journal.recover(at = 100).associate { it.lane.laneId to it.plan }
        assertEquals(LaneRecoveryPlan.Unknown(LaneRecovery.HOST_BOUND), plans["lane-m"])
        assertEquals(LaneRecoveryPlan.Reattach("codex:t-lane-d", cursorAt(3)), plans["lane-d"])
        assertEquals(LaneRecoveryPlan.Unknown(LaneRecovery.SHOWN_ONLY), plans["lane-f"])
        assertEquals(LaneRecoveryPlan.Redispatch, plans["lane-q"])
        assertEquals(LanePhase.OutcomeUnknown, journal.find("lane-m")?.phase)
        assertEquals(LanePhase.OutcomeUnknown, journal.find("lane-f")?.phase)
        assertEquals(LanePhase.Reconnecting, journal.find("lane-d")?.phase)
        assertEquals(queued, journal.find("lane-q"))

        val again = journal.recover(at = 200).associate { it.lane.laneId to it.plan }
        assertEquals(setOf("lane-d", "lane-q"), again.keys)
        assertEquals(LanePhase.Reconnecting, journal.find("lane-d")?.phase)
    }
}
