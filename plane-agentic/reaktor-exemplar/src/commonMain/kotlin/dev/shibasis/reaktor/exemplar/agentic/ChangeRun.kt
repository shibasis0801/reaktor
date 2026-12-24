package dev.shibasis.reaktor.exemplar.agentic

import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.GateRequest
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import kotlin.time.Duration.Companion.minutes

/** A change an agent proposes, with the digest a presence proof has to bind to before a red-list action runs. */
data class ProposedChange(
    val id: String,
    val effect: SafetyClass,
    val action: ProductionAction = ProductionAction.Ordinary,
    val bindingDigest: String = "",
) {
    val request: GateRequest get() = GateRequest(effect, bindingDigest, action)
}

enum class RunPhase {
    Idle,
    Verifying,
    AwaitingPresence,
}

/**
 * One agent change at a time: verified by every check pack, then applied, rejected or held for
 * human presence. A held change lapses back to [RunPhase.Idle] when nobody confirms it in time.
 */
object ChangeRun : StateMachine<RunPhase>(
    states = RunPhase.entries,
    entry = setOf(RunPhase.Idle),
    inFlight = setOf(RunPhase.AwaitingPresence),
    name = "ChangeRun",
) {
    val verify by move(RunPhase.Idle, into = RunPhase.Verifying)
    val apply by move(RunPhase.Verifying, into = RunPhase.Idle)
    val reject by move(RunPhase.Verifying, into = RunPhase.Idle)
    val hold by move(RunPhase.Verifying, into = RunPhase.AwaitingPresence)
    val confirm by move(RunPhase.AwaitingPresence, into = RunPhase.Idle)
    val lapse by move(RunPhase.AwaitingPresence, into = RunPhase.Idle, after = 15.minutes)
}
