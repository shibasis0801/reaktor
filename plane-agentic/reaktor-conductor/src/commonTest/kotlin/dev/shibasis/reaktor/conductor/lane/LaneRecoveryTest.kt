package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.CommandOutcome
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.UNKNOWN_OUTCOME
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.TimedMoves
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class LaneRecoveryTest {
    private val agent = AgentId("codex")
    private val handle = RunHandle("a".repeat(64), "/work/project", "run-1", provider = RuntimeKind.Codex)

    private fun leased(surface: PlacementSurface = PlacementSurface.Managed, resuming: Boolean = false) =
        HarnessLane("lane-1", HarnessProvider.Codex, "repo/lane", "o3", surface = surface, resuming = resuming)
            .attachHandle(handle)
            .acquireLease("lease-1", at = 0)

    private fun cursor(sequence: Long) = TranscriptCursor("stream-1", sequence)

    private fun bound(thread: String) = AgentEvent.Started(agent, ProviderSession(RuntimeKind.Codex, thread))

    private fun outcome(ok: Boolean, attributes: Map<String, String> = emptyMap()) =
        AgentOutcome(agent, "", ok, failure = if (ok) null else "Stopped", attributes = attributes)

    @Test
    fun pickupProgressAndOutcomeFoldFromProviderEventsAndReplaysChangeNothing() {
        val dispatched = leased().dispatch(at = 1)
        val picked = dispatched.observe(bound("thread-1"), cursor(1), 2)
        assertEquals(LanePhase.Running, picked.phase)
        assertEquals("codex:thread-1", picked.runHandle?.nativeAddress)

        val progressed = picked.observe(AgentEvent.Delta(agent, "working"), cursor(2), 3)
        assertEquals(3L, progressed.progressAtMillis)
        assertSame(progressed, progressed.observe(AgentEvent.Delta(agent, "working"), cursor(2), 4))

        val completed = progressed.observe(AgentEvent.Finished(agent, outcome(ok = true)), cursor(3), 5)
        assertEquals(LanePhase.Completed, completed.phase)
        assertSame(completed, completed.observe(AgentEvent.Delta(agent, "late"), cursor(4), 6))
    }

    @Test
    fun aVendorWithoutAnAddressableSessionIsShownAsUnavailable() {
        val dispatched = leased().dispatch(at = 1)
        val picked = dispatched.observe(bound("a/b"), cursor(1), 2)
        assertEquals(NativeAddressState.Unavailable, picked.runHandle?.nativeAddressState)
        val notPicked = dispatched.observe(AgentEvent.Finished(agent, outcome(ok = false)), cursor(1), 3)
        assertEquals(LanePhase.Failed, notPicked.phase)
        assertEquals("Stopped", notPicked.reason)
    }

    @Test
    fun aSessionEndingWithoutAnOutcomeIsUnknownNotFailed() {
        val running = leased().startRun(cursor(1), at = 1)
        val silent = outcome(ok = false, attributes = mapOf(UNKNOWN_OUTCOME to "true"))
        val unknown = running.observe(AgentEvent.Finished(agent, silent), cursor(2), 2)
        assertEquals(LanePhase.OutcomeUnknown, unknown.phase)
        assertEquals(LaneRecoveryPlan.Settled, LaneRecovery.plan(unknown))
    }

    @Test
    fun recoveryNeverResendsATurnThatLeftTheHost() {
        val leased = leased()
        assertEquals(RecoveredLane(leased, LaneRecoveryPlan.Redispatch), LaneRecovery.recover(leased, at = 9))

        val managed = LaneRecovery.recover(leased.dispatch(at = 1), at = 9)
        assertEquals(LaneRecoveryPlan.Unknown(LaneRecovery.HOST_BOUND), managed.plan)
        assertEquals(LanePhase.OutcomeUnknown, managed.lane.phase)

        val resumed = leased(PlacementSurface.Desktop, resuming = true)
        val unaddressed = LaneRecovery.recover(resumed.dispatch(at = 1), at = 9)
        assertEquals(LaneRecoveryPlan.Unknown(LaneRecovery.UNADDRESSED), unaddressed.plan)

        val shown = leased(PlacementSurface.Desktop).dispatch(at = 1).observe(bound("thread-8"), cursor(4), 2)
        assertEquals(LaneRecoveryPlan.Unknown(LaneRecovery.SHOWN_ONLY), LaneRecovery.recover(shown, at = 9).plan)

        val desktop = leased(PlacementSurface.Desktop, resuming = true).dispatch(at = 1)
            .observe(bound("thread-9"), cursor(4), 2)
        val rejoining = LaneRecovery.recover(desktop, at = 9)
        assertEquals(LaneRecoveryPlan.Reattach("codex:thread-9", cursor(4)), rejoining.plan)
        assertEquals(LanePhase.Reconnecting, rejoining.lane.phase)
        assertEquals(rejoining, LaneRecovery.recover(rejoining.lane, at = 9))

        val replayed = rejoining.lane.observe(bound("thread-9"), cursor(4), 10)
        assertEquals(LanePhase.Running, replayed.phase)
        assertEquals(cursor(4), replayed.cursor)
    }

    @Test
    fun aLaneIsCancelledOnlyWhenTheVendorTookTheInterruption() {
        val running = leased().startRun(cursor(1), at = 1)
        val refused = LaneRecovery.interrupted(running, CommandOutcome.Unsupported("stop in the app"), at = 2)
        assertIs<LaneTransitionOutcome.Refused>(refused)
        assertEquals(LanePhase.Running, refused.from)
        val stopped = assertIs<LaneTransitionOutcome.Advanced>(
            LaneRecovery.interrupted(running, CommandOutcome.Accepted, at = 2),
        )
        assertEquals(LanePhase.Cancelled, stopped.lane.phase)
    }

    @Test
    fun aRestoredLaneArmsItsStallDeadlineFromThePersistedPhaseStart() = runTest {
        val running = leased().startRun(cursor(1), at = 0)
        val persisted = Json.encodeToString(HarnessLane.serializer(), running)
        var lane = Json.decodeFromString(HarnessLane.serializer(), persisted)
        advanceTimeBy(9.minutes)
        val instance = MachineInstance.resume(LaneLifecycle, lane.checkpoint) { testScheduler.currentTime }
        val timers = TimedMoves(instance, backgroundScope) { lane = lane.timed(it) }
        advanceTimeBy(59.seconds)
        runCurrent()
        assertEquals(LanePhase.Running, lane.phase)
        advanceTimeBy(2.seconds)
        runCurrent()
        timers.close()
        assertEquals(LanePhase.Stalled, lane.phase)
        assertEquals(10.minutes.inWholeMilliseconds, lane.enteredAtMillis)
        assertEquals(LanePhase.Running, lane.progress(cursor(2), at = testScheduler.currentTime).phase)
    }
}
