package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.workspace.plan.PlanResources
import dev.shibasis.reaktor.state.MachinePosition
import dev.shibasis.reaktor.state.deadline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ExecutionProjectionTest {
    private val agent = AgentId("codex")

    private fun cursor(sequence: Long) = TranscriptCursor("stream-1", sequence)

    private fun lane(id: String) = HarnessLane(id, HarnessProvider.Codex, "repo/$id", "o3")

    private fun running(id: String, at: Long = 0L) = lane(id).acquireLease("lease-$id", at).startRun(cursor(1), at)

    private fun admitted(vararg lanes: HarnessLane): ExecutionProjection =
        lanes.fold(ExecutionProjection.Empty) { held, lane -> held.admit(lane, lane.enteredAtMillis).projection }

    @Test
    fun progressRepaintsOnlyItsOwnCardAndNeverLaysTheViewOutAgain() {
        var projection = admitted(running("lane-a"), running("lane-b"), running("lane-c"))
        val layout = projection.layoutRevision
        val order = projection.order
        val untouched = projection["lane-a"]
        for (sequence in 2L..40L) {
            val step = projection.observe("lane-b", AgentEvent.Delta(agent, "token"), cursor(sequence), at = sequence)
            assertFalse(step.delta.relayout)
            assertEquals(listOf("lane-b"), step.delta.repainted)
            assertEquals(step.delta.revision, step.projection["lane-b"]?.revision)
            projection = step.projection
        }
        assertEquals(layout, projection.layoutRevision)
        assertEquals(order, projection.order)
        assertSame(untouched, projection["lane-a"])
        assertEquals(40L, projection["lane-b"]?.lane?.cursor?.sequence)
    }

    @Test
    fun aReplayedEventOrSnapshotChangesNothing() {
        val progressed = admitted(running("lane-a"))
            .observe("lane-a", AgentEvent.Delta(agent, "x"), cursor(5), at = 5).projection
        val replay = progressed.observe("lane-a", AgentEvent.Delta(agent, "x"), cursor(5), at = 6)
        assertSame(progressed, replay.projection)
        assertFalse(replay.delta.changed)
        val snapshot = progressed.reconcile(progressed.rows.map { it.lane }, at = 7)
        assertSame(progressed, snapshot.projection)
        assertFalse(snapshot.delta.changed)
    }

    @Test
    fun onlyArrivingLeavingOrRebindingLaysTheViewOutAgain() {
        val subject = PlanResources.uri("hangar:plan-1", "events")
        val first = ExecutionProjection.Empty.admit(running("lane-a"), at = 0)
        assertEquals(listOf("lane-a"), first.delta.added)
        assertTrue(first.delta.relayout)
        val child = first.projection.admit(running("lane-b"), at = 1, parent = "lane-a")
        val bound = child.projection.bind("lane-b", subject)
        assertEquals(listOf("lane-b"), bound.delta.moved)
        assertEquals(subject, bound.projection["lane-b"]?.place?.subject)
        assertEquals("lane-a", bound.projection["lane-b"]?.place?.parent)
        assertEquals(child.projection.layoutRevision + 1, bound.projection.layoutRevision)
        assertFalse(bound.projection.bind("lane-b", subject).delta.changed)

        val left = bound.projection.reconcile(listOf(requireNotNull(bound.projection["lane-b"]).lane), at = 2)
        assertEquals(listOf("lane-a"), left.delta.removed)
        assertEquals(listOf("lane-b"), left.projection.order)
        assertEquals(subject, left.projection["lane-b"]?.place?.subject)

        assertFailsWith<IllegalArgumentException> {
            ExecutionPlace("lane-x", HarnessProvider.Codex, PlacementSurface.Managed, subject = "events")
        }
        assertFailsWith<IllegalArgumentException> { bound.projection.bind("lane-b", subject, parent = "lane-b") }
    }

    @Test
    fun reconcilingKeepsTheNewerCopyOfEachLaneAndAppendsLanesItNeverSaw() {
        val held = running("lane-a").progress(cursor(4), at = 4)
        val projection = admitted(held)
        val behind = projection.reconcile(listOf(running("lane-a")), at = 5)
        assertFalse(behind.delta.changed)
        assertEquals(held, behind.projection["lane-a"]?.lane)

        val ahead = held.progress(cursor(9), at = 9).pause(at = 10)
        val newer = projection.reconcile(listOf(ahead, running("lane-n")), at = 11)
        assertEquals(listOf("lane-a"), newer.delta.repainted)
        assertEquals(listOf("lane-n"), newer.delta.added)
        assertEquals(LanePhase.Paused, newer.projection["lane-a"]?.lane?.phase)
        assertEquals(listOf("lane-a", "lane-n"), newer.projection.order)

        val draining = held.beginDrain(at = 12)
        val drained = admitted(draining.progress(cursor(20), at = 13))
        assertFalse(drained.reconcile(listOf(draining), at = 14).delta.changed)
        assertFailsWith<IllegalArgumentException> { projection.reconcile(listOf(held, held), at = 15) }
    }

    @Test
    fun aDroppedLinkShowsUnfinishedLanesUnconfirmedUntilSomethingConfirmsThem() {
        val projection = admitted(running("lane-a"), running("lane-b"), running("lane-c").complete(at = 1))
        val dropped = projection.dropped(at = 50)
        assertTrue(dropped.delta.link)
        assertFalse(dropped.delta.relayout)
        assertEquals(listOf("lane-a", "lane-b"), dropped.delta.repainted)
        assertEquals(Freshness.Unconfirmed, dropped.projection.freshness("lane-a", now = 60)?.state)
        assertEquals(Freshness.Settled, dropped.projection.freshness("lane-c", now = 60)?.state)
        assertSame(dropped.projection, dropped.projection.dropped(at = 70).projection)

        val heard = dropped.projection.observe("lane-a", AgentEvent.Delta(agent, "back"), cursor(2), at = 80)
        assertEquals(listOf("lane-a"), heard.delta.repainted)
        assertEquals(Freshness.Live, heard.projection.freshness("lane-a", now = 81)?.state)
        assertEquals(Freshness.Unconfirmed, heard.projection.freshness("lane-b", now = 81)?.state)

        val synced = heard.projection.reconcile(heard.projection.rows.map { it.lane }, at = 90)
        assertTrue(synced.delta.link)
        assertEquals(listOf("lane-b"), synced.delta.repainted)
        assertNull(synced.projection.droppedAt)
        assertEquals(Freshness.Live, synced.projection.freshness("lane-b", now = 91)?.state)
    }

    @Test
    fun freshnessComesFromTheLifecycleTimersRatherThanAThresholdOfTheView() {
        val start = 1_000L
        val running = lane("lane-a").acquireLease("lease", start).startRun(cursor(1), start)
        val live = running.freshness(now = start + 9.minutes.inWholeMilliseconds)
        assertEquals(Freshness.Live, live.state)
        assertEquals(LaneLifecycle.stall.name, live.next)
        assertEquals(start + 10.minutes.inWholeMilliseconds, live.deadline)
        assertEquals(1.minutes.inWholeMilliseconds, live.remainingMillis(start + 9.minutes.inWholeMilliseconds))
        assertEquals(Freshness.Overdue, running.freshness(now = start + 10.minutes.inWholeMilliseconds).state)

        val paused = running.pause(at = start + 1)
        val quiet = paused.freshness(start + 1.hours.inWholeMilliseconds)
        assertEquals(LaneFreshness(Freshness.Quiet, heardAt = start), quiet)
        assertNull(LaneLifecycle.timer(LanePhase.Paused))

        val dispatched = lane("lane-b").acquireLease("lease", start).dispatch(start)
        assertEquals(LaneLifecycle.pickupLapsed.name, dispatched.freshness(start).next)
        assertEquals(start + 30.minutes.inWholeMilliseconds, dispatched.freshness(start).deadline)
        val leased = lane("lane-c").acquireLease("lease", start)
        assertEquals(start + 60.seconds.inWholeMilliseconds, leased.freshness(start).deadline)
        assertEquals(Freshness.Settled, running.complete(at = start + 2).freshness(now = Long.MAX_VALUE).state)
    }

    @Test
    fun aFiredTimerRepaintsItsLaneAndAStaleOneIsIgnored() {
        val running = running("lane-a")
        val deadline = LaneLifecycle.stall.deadline(running.enteredAtMillis)
        val stall = MachinePosition(LanePhase.Stalled, running.visit + 1, LaneLifecycle.stall, deadline)
        val stalled = admitted(running).timed("lane-a", stall, at = deadline)
        assertEquals(listOf("lane-a"), stalled.delta.repainted)
        assertFalse(stalled.delta.relayout)
        assertEquals(LanePhase.Stalled, stalled.projection["lane-a"]?.lane?.phase)
        assertEquals(Freshness.Live, stalled.projection.freshness("lane-a", now = deadline + 1)?.state)
        assertSame(stalled.projection, stalled.projection.timed("lane-a", stall, at = deadline + 1).projection)
    }

    @Test
    fun aFactAboutAnUnknownLaneAsksForAReconcileAndAStaleWriteIsIgnored() {
        val projection = admitted(running("lane-a"))
        val ghost = projection.observe("lane-z", AgentEvent.Delta(agent, "?"), cursor(2), at = 1)
        assertEquals(listOf("lane-z"), ghost.delta.unmatched)
        assertFalse(ghost.delta.changed)
        assertSame(projection, ghost.projection)

        val lane = requireNotNull(projection["lane-a"]).lane
        val paused = projection.record(lane.pause(at = 2), at = 2)
        assertEquals(listOf("lane-a"), paused.delta.repainted)
        assertEquals(Freshness.Quiet, paused.projection.freshness("lane-a", now = 3)?.state)
        assertSame(paused.projection, paused.projection.record(lane, at = 3).projection)
    }
}
