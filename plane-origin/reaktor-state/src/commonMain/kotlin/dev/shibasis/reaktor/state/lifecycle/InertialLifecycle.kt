package dev.shibasis.reaktor.state.lifecycle

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Activating
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Active
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Deactivating
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Failed
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Inactive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Where a component that cannot stop halfway stands. */
enum class InertialPhase { Inactive, Activating, Active, Deactivating, Failed }

/** What such a component hears, in the order [InertialLifecycle] declares the moves they take. */
enum class InertialSignal { Activate, Activated, Deactivate, Deactivated, Fail, Stall }

/**
 * The lifecycle of a component that cannot stop halfway. Activation and deactivation are in flight: once
 * started, each runs to its end — it settles, fails, or stalls past [settle] — before the opposite intent
 * is heard. [InertialPhase.Failed] is final; a host replaces a failed component rather than reviving it.
 */
class InertialLifecycle(
    settle: Duration = DefaultSettle,
    kernelBackend: KernelBackend = KernelBackend.Auto,
) : StateMachine<InertialPhase>(
    states = InertialPhase.entries,
    entry = setOf(Inactive),
    finals = setOf(Failed),
    inFlight = setOf(Activating, Deactivating),
    kernelBackend = kernelBackend,
) {
    val activate by move(Inactive, Activating)
    val activated by move(Activating, Active)
    val deactivate by move(Active, Deactivating)
    val deactivated by move(Deactivating, Inactive)
    val fail by move(setOf(Activating, Active, Deactivating), Failed)
    val stall by move(setOf(Activating, Deactivating), Failed, after = settle)

    companion object {
        val DefaultSettle: Duration = 30.seconds
    }
}
