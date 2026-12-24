package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.lane.LanePhase.Cancelled
import dev.shibasis.reaktor.conductor.lane.LanePhase.Completed
import dev.shibasis.reaktor.conductor.lane.LanePhase.Dispatched
import dev.shibasis.reaktor.conductor.lane.LanePhase.Draining
import dev.shibasis.reaktor.conductor.lane.LanePhase.Failed
import dev.shibasis.reaktor.conductor.lane.LanePhase.Idle
import dev.shibasis.reaktor.conductor.lane.LanePhase.Leased
import dev.shibasis.reaktor.conductor.lane.LanePhase.OutcomeUnknown
import dev.shibasis.reaktor.conductor.lane.LanePhase.Paused
import dev.shibasis.reaktor.conductor.lane.LanePhase.Reconnecting
import dev.shibasis.reaktor.conductor.lane.LanePhase.Running
import dev.shibasis.reaktor.conductor.lane.LanePhase.Stalled
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
enum class LanePhase {
    Idle,
    Leased,
    Dispatched,
    Running,
    Stalled,
    Paused,
    Draining,
    Reconnecting,
    Completed,
    Failed,
    Cancelled,
    OutcomeUnknown,
}

/**
 * Lifecycle of a multi-harness execution lane: lease, delivery to the vendor and its pickup, progress and stalls,
 * pause and drain, reconnection after the host lost the live session, and terminal outcomes.
 *
 * [Dispatched] means the turn left the host and the vendor has not yet bound a session. [OutcomeUnknown] is final and
 * never re-sent: the turn may already have acted, so a person decides what happens next.
 */
object LaneLifecycle : StateMachine<LanePhase>(
    states = LanePhase.entries,
    entry = setOf(Idle),
    finals = setOf(Completed, Failed, Cancelled, OutcomeUnknown),
    inFlight = setOf(Leased, Dispatched, Running, Stalled, Draining, Reconnecting),
) {
    val acquireLease by move(Idle, into = Leased)
    val leaseExpired by move(Leased, into = Cancelled, after = 60.seconds)
    val dispatch by move(Leased, into = Dispatched)
    val pickUp by move(Dispatched, into = Running)
    val pickupLapsed by move(Dispatched, into = OutcomeUnknown, after = 30.minutes)
    val startRun by move(Leased, into = Running)
    val progress by move(setOf(Running, Stalled), into = Running)
    val stall by move(Running, into = Stalled, after = 10.minutes)
    val stallLapsed by move(Stalled, into = OutcomeUnknown, after = 30.minutes)
    val pause by move(Running, into = Paused)
    val resume by move(Paused, into = Running)
    val beginDrain by move(Running, into = Draining)
    val drainTimeout by move(Draining, into = Failed, after = 5.minutes)
    val detach by move(setOf(Dispatched, Running, Stalled, Paused, Draining), into = Reconnecting)
    val reattach by move(Reconnecting, into = Running)
    val reconnectLapsed by move(Reconnecting, into = OutcomeUnknown, after = 2.minutes)
    val lose by move(setOf(Dispatched, Running, Stalled, Paused, Draining, Reconnecting), into = OutcomeUnknown)
    val complete by move(setOf(Running, Stalled, Paused, Draining, Reconnecting), into = Completed)
    val fail by move(setOf(Leased, Dispatched, Running, Stalled, Paused, Draining, Reconnecting), into = Failed)
    val cancel by move(
        setOf(Idle, Leased, Dispatched, Running, Stalled, Paused, Draining, Reconnecting),
        into = Cancelled,
    )
}
