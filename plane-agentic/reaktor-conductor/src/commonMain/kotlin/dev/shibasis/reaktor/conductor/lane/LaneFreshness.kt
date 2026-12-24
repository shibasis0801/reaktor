package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.deadline
import kotlinx.serialization.Serializable

@Serializable
enum class Freshness {
    /** In flight, inside the window its phase allows before a timer moves it. */
    Live,

    /** Neither in flight nor finished, so nothing arrives until someone moves it: idle or paused. */
    Quiet,

    /** Past the deadline its phase arms, so the phase shown is older than the one the host records next. */
    Overdue,

    /** The link to the host dropped after this lane was last confirmed; what shows is its last known state. */
    Unconfirmed,

    /** Finished. Nothing more arrives. */
    Settled,
}

/**
 * How current a lane is, read from [LaneLifecycle]'s own timers rather than a threshold a view picks: [next] is the
 * timed move the lane's phase arms and [deadline] the instant it fires; [heardAt] is the vendor's last progress.
 */
@Serializable
data class LaneFreshness(
    val state: Freshness,
    val heardAt: Long? = null,
    val next: String? = null,
    val deadline: Long? = null,
) {
    fun remainingMillis(now: Long): Long? = deadline?.let { (it - now).coerceAtLeast(0L) }
}

/** The timed move that fires first from [phase], or null when nothing moves a lane there on its own. */
fun LaneLifecycle.timer(phase: LanePhase): Move<LanePhase>? =
    moves(phase).filter { it.isTimed }.minByOrNull { it.afterMillis }

/**
 * Freshness at [now]. [confirmedAt] is when the host last vouched for this copy of the lane and [droppedAt] when the
 * link to it dropped, if it has; a lane confirmed before the drop is shown as [Freshness.Unconfirmed].
 */
fun HarnessLane.freshness(now: Long, confirmedAt: Long = enteredAtMillis, droppedAt: Long? = null): LaneFreshness {
    val timer = LaneLifecycle.timer(phase)
    val deadline = timer?.deadline(enteredAtMillis)
    val state = when {
        isFinished -> Freshness.Settled
        droppedAt != null && confirmedAt <= droppedAt -> Freshness.Unconfirmed
        deadline != null && now >= deadline -> Freshness.Overdue
        phase in LaneLifecycle.inFlight -> Freshness.Live
        else -> Freshness.Quiet
    }
    return LaneFreshness(state, progressAtMillis, timer?.name, deadline)
}
