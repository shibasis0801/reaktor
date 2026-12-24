package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.CommandOutcome
import dev.shibasis.reaktor.conductor.placement.PlacementSurface

/** What a host may do with a persisted lane after it lost the live session, without repeating a turn's effects. */
sealed interface LaneRecoveryPlan {
    data object Settled : LaneRecoveryPlan

    /** The turn never left the host, so sending it now is its first delivery. */
    data object Redispatch : LaneRecoveryPlan

    /** The vendor session outlived the host: follow [address] again, past what [cursor] already covers. */
    data class Reattach(val address: String, val cursor: TranscriptCursor?) : LaneRecoveryPlan

    /** Whether the turn acted cannot be known, so it is never sent again. */
    data class Unknown(val reason: String) : LaneRecoveryPlan
}

data class RecoveredLane(val lane: HarnessLane, val plan: LaneRecoveryPlan)

object LaneRecovery {
    const val REJOINING = "The host restarted; rejoining the vendor session"
    const val CUSTOM_HARNESS = "A custom harness declares no way to rejoin its session; its turn may have acted"
    const val HOST_BOUND = "The session ran as a child of the host and ended with it; its turn may have acted"
    const val UNADDRESSED = "The vendor never published a session address; sending the turn again could repeat it"
    const val SHOWN_ONLY = "Hangar's own Codex app-server ran the turn and the Codex app only showed it; " +
        "the turn ended with the host and may have acted"
    const val REJOINABLE = "The session lives in the vendor's own app and outlives the host; Hangar rejoins it " +
        "past the transcript cursor once the vendor published its address"

    fun plan(lane: HarnessLane): LaneRecoveryPlan {
        val address = lane.runHandle?.takeIf { it.nativeAddressState == NativeAddressState.Published }?.nativeAddress
        val lost = unrejoinable(lane.provider, lane.surface, lane.resuming)
        return when {
            lane.isFinished -> LaneRecoveryPlan.Settled
            lane.phase == LanePhase.Idle || lane.phase == LanePhase.Leased -> LaneRecoveryPlan.Redispatch
            lost != null -> LaneRecoveryPlan.Unknown(lost)
            address == null -> LaneRecoveryPlan.Unknown(UNADDRESSED)
            else -> LaneRecoveryPlan.Reattach(address, lane.cursor)
        }
    }

    /** What a restart does to an unfinished turn of [provider] on [surface], by the rule [plan] applies. */
    fun afterRestart(provider: HarnessProvider, surface: PlacementSurface, resuming: Boolean = false): String =
        unrejoinable(provider, surface, resuming) ?: REJOINABLE

    /** A rejoinable lane waits in [LanePhase.Reconnecting] under its timer; any other settles as unknown. */
    fun recover(lane: HarnessLane, at: Long): RecoveredLane {
        val plan = plan(lane)
        val recovered = when (plan) {
            LaneRecoveryPlan.Settled, LaneRecoveryPlan.Redispatch -> lane
            is LaneRecoveryPlan.Reattach -> lane.rejoining(at)
            is LaneRecoveryPlan.Unknown -> lane.lose(at, plan.reason)
        }
        return RecoveredLane(recovered, plan)
    }

    /** Cancelled only when the vendor took the interruption; otherwise the lane stays where it is and says why. */
    fun interrupted(lane: HarnessLane, outcome: CommandOutcome, at: Long): LaneTransitionOutcome = when (outcome) {
        CommandOutcome.Accepted -> lane.tryMove(LaneLifecycle.cancel, at, "Interrupted")
        is CommandOutcome.Unsupported -> lane.refused("The vendor cannot interrupt this session: ${outcome.capability}")
        is CommandOutcome.Stale -> lane.refused("The turn had already ended; its outcome arrives with it")
        is CommandOutcome.Failed -> lane.refused("The interruption did not reach the vendor: ${outcome.reason}")
    }

    private fun HarnessLane.rejoining(at: Long): HarnessLane =
        takeIf { it.phase == LanePhase.Reconnecting } ?: detach(at, REJOINING)

    /** A fresh Codex desktop turn runs in Hangar's app-server child, which wakes the app only to show the thread. */
    private fun unrejoinable(provider: HarnessProvider, surface: PlacementSurface, resuming: Boolean): String? = when {
        provider == HarnessProvider.Custom -> CUSTOM_HARNESS
        surface == PlacementSurface.Managed -> HOST_BOUND
        provider == HarnessProvider.Codex && !resuming -> SHOWN_ONLY
        else -> null
    }

    private fun HarnessLane.refused(why: String): LaneTransitionOutcome.Refused =
        LaneTransitionOutcome.Refused(laneId, phase, why)
}
