package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.work.graph.Refusal
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class HarnessLaneTest {
    @Test
    fun laneLifecycleStateMachineIsValidWithBoundedInFlightExits() {
        val exploration = LaneLifecycle.assertValid()
        assertEquals(
            listOf(LaneLifecycle.acquireLease, LaneLifecycle.startRun, LaneLifecycle.complete),
            exploration.shortestPath(LanePhase.Completed)?.map { it.move },
        )
        assertEquals(
            listOf(LaneLifecycle.acquireLease, LaneLifecycle.startRun, LaneLifecycle.pause),
            exploration.shortestPath(LanePhase.Paused)?.map { it.move },
        )
        assertEquals(
            listOf(LaneLifecycle.acquireLease, LaneLifecycle.startRun, LaneLifecycle.beginDrain),
            exploration.shortestPath(LanePhase.Draining)?.map { it.move },
        )
        assertEquals(
            listOf(LaneLifecycle.acquireLease, LaneLifecycle.startRun, LaneLifecycle.stall),
            exploration.shortestPath(LanePhase.Stalled)?.map { it.move },
        )
        val rejoin = exploration.shortestPath(LanePhase.Reconnecting)?.map { it.move }
        assertEquals(3, rejoin?.size)
        assertEquals(LaneLifecycle.detach, rejoin?.last())
    }

    @Test
    fun harnessLaneAdvancesThroughLeaseRunPauseDrainCompleteAndRoundTripsJson() {
        val idle = HarnessLane(
            laneId = "neon-1r",
            provider = HarnessProvider.Antigravity,
            workspaceRoot = "worktrees/feature-lane",
            modelTier = "pro",
        )
        assertEquals(RuntimeKind.Gemini, idle.provider.toRuntimeKind())
        assertEquals(RuntimeKind.ClaudeCode, HarnessProvider.Claude.toRuntimeKind())
        assertEquals(RuntimeKind.Codex, HarnessProvider.Codex.toRuntimeKind())
        assertEquals(RuntimeKind.Local, HarnessProvider.Custom.toRuntimeKind())

        val leased = idle.acquireLease("lease-42", at = 10)
        assertEquals(LanePhase.Leased, leased.phase)
        assertEquals("lease-42", leased.capacityLeaseId)
        assertEquals(1L, leased.visit)

        val opening = TranscriptCursor(streamId = "stream-1", sequence = 1L, lastEventId = "ev-1")
        val running = leased.startRun(opening, at = 20)
            .progress(TranscriptCursor(streamId = "stream-1", sequence = 5L, lastEventId = "ev-5"), at = 30)
        assertEquals(LanePhase.Running, running.phase)
        assertEquals(5L, running.cursor?.sequence)
        assertEquals(30L, running.progressAtMillis)
        assertEquals(30L, running.enteredAtMillis)

        val resumed = running.pause(at = 40).resume(at = 50)
        assertEquals(LanePhase.Running, resumed.phase)

        val completed = resumed.beginDrain(at = 60).complete(at = 70)
        assertEquals(LanePhase.Completed, completed.phase)
        assertEquals(completed.visit, completed.checkpoint.taken)
        assertEquals("complete", completed.checkpoint.verb)

        val encoded = Json.encodeToString(HarnessLane.serializer(), completed)
        assertEquals(completed, Json.decodeFromString(HarnessLane.serializer(), encoded))
    }

    @Test
    fun harnessLaneRejectsIllegalMovesTraversalRootsAndMissingCustomOrLeaseFields() {
        val idle = HarnessLane(
            laneId = "worker-1",
            provider = HarnessProvider.Claude,
            workspaceRoot = "repo/lane",
            modelTier = "sonnet",
        )
        assertFailsWith<Refusal> { idle.complete(at = 1) }
        assertIs<LaneTransitionOutcome.Refused>(idle.tryMove(LaneLifecycle.pause, at = 1))

        val running = idle.acquireLease("lease-1", at = 1).startRun(TranscriptCursor("s1", sequence = 10L), at = 2)
        assertSame(running, running.progress(TranscriptCursor("s1", sequence = 9L), at = 3))
        assertSame(running, running.progress(TranscriptCursor("s1", sequence = 10L), at = 3))
        assertFailsWith<IllegalArgumentException> {
            running.progress(TranscriptCursor("other-stream", sequence = 11L), at = 3)
        }
        assertFailsWith<IllegalArgumentException> {
            running.pause(at = 4).progress(TranscriptCursor("s1", sequence = 11L), at = 5)
        }
        assertFailsWith<IllegalArgumentException> {
            HarnessLane("bad", HarnessProvider.Codex, "../outside", "o3")
        }
        assertFailsWith<IllegalArgumentException> {
            HarnessLane("custom-1", HarnessProvider.Custom, "repo/lane", "local")
        }
        assertFailsWith<IllegalArgumentException> {
            HarnessLane("unleased", HarnessProvider.Codex, "repo/lane", "o3", phase = LanePhase.Running)
        }
    }
}
