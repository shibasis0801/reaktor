package dev.shibasis.reaktor.conductor.continuity

import dev.shibasis.reaktor.conductor.lane.HarnessLane
import dev.shibasis.reaktor.conductor.lane.HarnessProvider
import dev.shibasis.reaktor.conductor.lane.LaneLifecycle
import dev.shibasis.reaktor.conductor.lane.LanePhase
import dev.shibasis.reaktor.conductor.lane.LaneRecovery
import dev.shibasis.reaktor.conductor.lane.LaneRecoveryPlan
import dev.shibasis.reaktor.conductor.lane.NativeAddressState
import dev.shibasis.reaktor.conductor.lane.TranscriptCursor
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import kotlinx.serialization.Serializable

@Serializable
enum class SessionVisibility {
    /** The session runs as a child of the host; no vendor app shows it and it ends with the host. */
    HostChild,

    /** The vendor app shows a turn the host's own child runs; the person sees it but cannot keep it alive. */
    ShownInVendorApp,

    /** The vendor app holds the session; the person can open it there and it outlives the host. */
    VendorApp,
}

/**
 * What the host can and cannot promise about delivering a turn of [provider] on [surface], declared before the turn
 * leaves. [afterRestart] is the same sentence [LaneRecovery] applies when the host comes back.
 */
@Serializable
data class DeliveryBoundary(
    val provider: HarnessProvider,
    val surface: PlacementSurface,
    val resuming: Boolean,
    val visibility: SessionVisibility,
    val rejoinable: Boolean,
    val afterRestart: String,
) {
    companion object {
        fun of(provider: HarnessProvider, surface: PlacementSurface, resuming: Boolean = false): DeliveryBoundary {
            val afterRestart = LaneRecovery.afterRestart(provider, surface, resuming)
            val visibility = when {
                provider == HarnessProvider.Custom || surface == PlacementSurface.Managed -> SessionVisibility.HostChild
                provider == HarnessProvider.Codex && !resuming -> SessionVisibility.ShownInVendorApp
                else -> SessionVisibility.VendorApp
            }
            return DeliveryBoundary(
                provider = provider,
                surface = surface,
                resuming = resuming,
                visibility = visibility,
                rejoinable = afterRestart == LaneRecovery.REJOINABLE,
                afterRestart = afterRestart,
            )
        }

        fun of(lane: HarnessLane): DeliveryBoundary = of(lane.provider, lane.surface, lane.resuming)
    }
}

/** How far a turn provably got, read only from what the vendor reported back, never from what the host sent. */
@Serializable
sealed interface DeliveryProof {
    /** The turn never left the host; sending it now is its first delivery. */
    @Serializable
    data object NotSent : DeliveryProof

    /** The turn left the host and no vendor ever bound a session for it. */
    @Serializable
    data object Unconfirmed : DeliveryProof

    /** The vendor bound a session and reported through [cursor]; [address] names it when the vendor published one. */
    @Serializable
    data class Observed(val cursor: TranscriptCursor, val address: String? = null) : DeliveryProof

    companion object {
        fun of(lane: HarnessLane): DeliveryProof {
            val cursor = lane.cursor
            val address = lane.runHandle?.takeIf { it.nativeAddressState == NativeAddressState.Published }
                ?.nativeAddress
            return when {
                cursor != null -> Observed(cursor, address)
                lane.leftHost -> Unconfirmed
                else -> NotSent
            }
        }

        /**
         * Without a cursor the only move out of a lease that keeps the lane alive is a dispatch, so a lane that took a
         * third move or last dispatched has left the host.
         */
        private val HarnessLane.leftHost: Boolean
            get() = visit >= 3 || (visit == 2L && lastMove == LaneLifecycle.dispatch.name)
    }
}

/** Where a lane stands for whoever has to carry its work on. */
@Serializable
sealed interface ContinuityState {
    @Serializable
    data object Queued : ContinuityState

    @Serializable
    data object Live : ContinuityState

    @Serializable
    data object Paused : ContinuityState

    /** The host is following the vendor session again past [cursor]. */
    @Serializable
    data class Rejoining(val address: String?, val cursor: TranscriptCursor?) : ContinuityState

    /** The turn's effects cannot be known, so it is never sent again: a person or a handoff carries the work on. */
    @Serializable
    data class Lost(val reason: String) : ContinuityState

    @Serializable
    data class Settled(val phase: LanePhase) : ContinuityState
}

/** The delivery boundary, the delivery proof and the continuity of one lane, read together. */
@Serializable
data class LaneContinuity(
    val laneId: String,
    val boundary: DeliveryBoundary,
    val proof: DeliveryProof,
    val state: ContinuityState,
) {
    val needsHandoff: Boolean get() = state is ContinuityState.Lost

    companion object {
        fun of(lane: HarnessLane): LaneContinuity =
            LaneContinuity(lane.laneId, DeliveryBoundary.of(lane), DeliveryProof.of(lane), stateOf(lane))

        private fun stateOf(lane: HarnessLane): ContinuityState = when (lane.phase) {
            LanePhase.Idle, LanePhase.Leased -> ContinuityState.Queued
            LanePhase.Dispatched, LanePhase.Running, LanePhase.Stalled, LanePhase.Draining -> ContinuityState.Live
            LanePhase.Paused -> ContinuityState.Paused
            LanePhase.Reconnecting -> when (val plan = LaneRecovery.plan(lane)) {
                is LaneRecoveryPlan.Reattach -> ContinuityState.Rejoining(plan.address, plan.cursor)
                is LaneRecoveryPlan.Unknown -> ContinuityState.Lost(plan.reason)
                else -> ContinuityState.Rejoining(null, lane.cursor)
            }
            LanePhase.OutcomeUnknown -> ContinuityState.Lost(lane.reason ?: LaneRecovery.UNADDRESSED)
            LanePhase.Completed, LanePhase.Failed, LanePhase.Cancelled -> ContinuityState.Settled(lane.phase)
        }
    }
}
