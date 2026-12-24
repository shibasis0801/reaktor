package dev.shibasis.reaktor.ffi.prototype

import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration.Companion.seconds

enum class HotSwapPhase {
    Cold,
    Booting,
    Ready,
    Swapping,
    Faulted,
    Closed,
}

/**
 * Control-state machine governing atomic Hermes VM hot-swaps over a persistent `rffi_runtime`.
 *
 * Guarantees that failed or contract-drifted swaps return cleanly to [HotSwapPhase.Ready]
 * (preserving the active VM) or enter [HotSwapPhase.Faulted] only on initial boot failure.
 */
object HotSwapLifecycle : StateMachine<HotSwapPhase>(
    states = HotSwapPhase.entries,
    entry = setOf(HotSwapPhase.Cold),
    finals = setOf(HotSwapPhase.Closed),
    inFlight = setOf(HotSwapPhase.Booting, HotSwapPhase.Swapping),
    name = "HotSwapLifecycle",
) {
    val beginBoot by move(setOf(HotSwapPhase.Cold, HotSwapPhase.Faulted), into = HotSwapPhase.Booting)
    val bootReady by move(HotSwapPhase.Booting, into = HotSwapPhase.Ready)
    val bootFailed by move(HotSwapPhase.Booting, into = HotSwapPhase.Faulted)
    val bootTimedOut by move(HotSwapPhase.Booting, into = HotSwapPhase.Faulted, after = 10.seconds)
    val beginSwap by move(HotSwapPhase.Ready, into = HotSwapPhase.Swapping)
    val swapCommitted by move(HotSwapPhase.Swapping, into = HotSwapPhase.Ready)
    val swapRejected by move(HotSwapPhase.Swapping, into = HotSwapPhase.Ready)
    val swapTimedOut by move(HotSwapPhase.Swapping, into = HotSwapPhase.Ready, after = 10.seconds)
    val close by move(
        setOf(HotSwapPhase.Cold, HotSwapPhase.Ready, HotSwapPhase.Faulted),
        into = HotSwapPhase.Closed,
    )
}
