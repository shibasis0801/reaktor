package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.gate.Evidence
import dev.shibasis.reaktor.tooling.gate.GateKernel
import dev.shibasis.reaktor.tooling.gate.GateSpec
import dev.shibasis.reaktor.tooling.gate.ProofVerification
import dev.shibasis.reaktor.tooling.operation.Access
import kotlinx.serialization.Serializable

@Serializable
enum class TrustedLocalAgent { Claude, Gemini, Codex }

/** The host classifies production actions from trusted operation descriptors and environment bindings. */
object MandatoryProductionRedList {
    fun requiresPresence(action: ProductionAction): Boolean = GateSpec.requiredEvidence[action.ordinal] != Evidence.None
}

@Serializable
data class GateRequest(
    val effect: SafetyClass,
    val bindingDigest: String,
    val productionAction: ProductionAction,
)

/** The host selects a seat policy using the authenticated local connection or organization configuration. */
@Serializable
data class OperationSeatPolicy(
    val mode: SeatMode,
    val allow: SafetyClass = GateSpec.allow[mode.ordinal],
    val ask: SafetyClass = GateSpec.ask[mode.ordinal],
    val prohibited: Set<SafetyClass> = emptySet(),
) {
    /** Classifies the effect for catalog display. Execution uses [authorize] with the production classification. */
    fun access(effect: SafetyClass): Access = assess(effect, ProductionAction.Ordinary)

    fun assess(effect: SafetyClass, action: ProductionAction): Access =
        GateKernel.select().decide(this, effect, action, CallerProofKind.UnsignedAgent, ProofVerification.Unverified)

    suspend fun authorize(
        request: GateRequest,
        proof: CallerProof = CallerProof.UnsignedAgent,
        verifier: PresenceVerifier = PresenceVerifier { _, _ -> false },
    ): Access {
        val access = assess(request.effect, request.productionAction)
        if (access != Access.Ask) return access
        if (request.bindingDigest.isBlank() || proof.bindingDigest() != request.bindingDigest) return Access.Ask
        val withProof = GateKernel.select().decide(
            this, request.effect, request.productionAction, proof.kind(), ProofVerification.Verified,
        )
        if (withProof != Access.Allowed) return withProof
        return if (verifier.verify(proof, request.bindingDigest)) withProof else Access.Ask
    }

    companion object {
        fun forLocal(
            agent: TrustedLocalAgent,
            mode: SeatMode = SeatMode.FullAccess,
        ): OperationSeatPolicy = when (agent) {
            TrustedLocalAgent.Claude, TrustedLocalAgent.Gemini, TrustedLocalAgent.Codex -> OperationSeatPolicy(mode)
        }
    }
}

/** Names here refer to authenticated seats. A transport must establish the identity before policy selection. */
object PrincipalPolicy {
    val local = setOf(
        "claude", "claude-code", "gemini", "gemini-neon", "gemini-carbon", "gemini-argon", "gemini-hydrogen",
        "codex", "antigravity", "agy", "cli", "hangar", "mobile", "spawned",
    )
    val guarded = setOf("mcp", "public", "untrusted")

    fun mode(seat: String?): SeatMode = when (seat) {
        in local -> SeatMode.FullAccess
        in guarded -> SeatMode.Guarded
        else -> SeatMode.ReadOnly
    }
}
