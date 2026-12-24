package dev.shibasis.reaktor.graph.composition

import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration.Companion.seconds

/**
 * Control phases of a live runtime activation modeled after Cordis's inertial lifecycle.
 *
 * A provider's bindings are published only while in [Active], so entering [Deactivating]
 * withdraws them from every dependent's target view before any teardown inverse runs.
 */
enum class FiberPhase {
    Inactive,
    Activating,
    Active,
    Deactivating,
    Failed,
}

/**
 * Compiled O(1) transition table governing live fiber lifecycle phases.
 */
object FiberLifecycle : StateMachine<FiberPhase>(
    states = FiberPhase.entries,
    entry = setOf(FiberPhase.Inactive),
    inFlight = setOf(FiberPhase.Activating, FiberPhase.Deactivating),
    name = "FiberLifecycle",
) {
    val begin by move(FiberPhase.Inactive, into = FiberPhase.Activating)
    val finish by move(FiberPhase.Activating, into = FiberPhase.Active)
    val divert by move(FiberPhase.Activating, into = FiberPhase.Deactivating)
    val leave by move(FiberPhase.Active, into = FiberPhase.Deactivating)
    val unload by move(FiberPhase.Deactivating, into = FiberPhase.Inactive)
    val fail by move(setOf(FiberPhase.Activating, FiberPhase.Deactivating), into = FiberPhase.Failed)
    val timeout by move(
        setOf(FiberPhase.Activating, FiberPhase.Deactivating),
        into = FiberPhase.Failed,
        after = 30.seconds,
    )
    val retryReset by move(FiberPhase.Failed, into = FiberPhase.Inactive)
}

/**
 * Typed payload carried alongside each [FiberPhase] so illegal state combinations cannot exist.
 */
sealed interface FiberState {
    val phase: FiberPhase

    data object Inactive : FiberState {
        override val phase: FiberPhase = FiberPhase.Inactive
    }

    data class Activating(
        val target: ResolutionTarget,
        val committed: CommittedView,
    ) : FiberState {
        override val phase: FiberPhase = FiberPhase.Activating
    }

    data class Active(
        val committed: CommittedView,
    ) : FiberState {
        override val phase: FiberPhase = FiberPhase.Active
    }

    data class Deactivating(
        val committed: CommittedView,
        val pendingTarget: ResolutionTarget?,
    ) : FiberState {
        override val phase: FiberPhase = FiberPhase.Deactivating
    }

    data class Failed(
        val cause: Throwable,
    ) : FiberState {
        override val phase: FiberPhase = FiberPhase.Failed
    }
}

/**
 * Frozen identity digest of the provider fibers currently satisfying a fiber's dependencies.
 */
data class ResolutionTarget(
    val providers: Map<CoeffectKey<*, *>, String>,
)

val FiberState.isInstalled: Boolean
    get() = this is FiberState.Activating || this is FiberState.Active || this is FiberState.Deactivating

val FiberState.committedOrNull: CommittedView?
    get() = when (this) {
        is FiberState.Activating -> committed
        is FiberState.Active -> committed
        is FiberState.Deactivating -> committed
        is FiberState.Inactive, is FiberState.Failed -> null
    }
