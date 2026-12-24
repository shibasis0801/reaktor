package dev.shibasis.reaktor.tooling.gate

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalEvent
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalLifecycle
import dev.shibasis.reaktor.tooling.mcp.door.CallerProofKind
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State
import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.moveFor
import dev.shibasis.reaktor.tooling.operation.Access

internal object PolicyKernel : GateKernel {
    override val backend = GateKernelBackend.PureKotlin

    override fun covers(higher: SafetyClass, lower: SafetyClass): Boolean =
        (GateSpec.coverage[higher.rank] and (1 shl lower.rank)) != 0

    override fun decide(
        policy: OperationSeatPolicy,
        effect: SafetyClass,
        action: ProductionAction,
        proof: CallerProofKind,
        verification: ProofVerification,
    ): Access {
        val access = seatAccess(policy, effect)
        val required = GateSpec.requiredEvidence[action.ordinal]
        if (access == Access.Refused || (access == Access.Allowed && required == Evidence.None)) return access
        val evidence = if (verification == ProofVerification.Verified) {
            GateSpec.proofEvidence[proof.ordinal]
        } else {
            Evidence.None
        }
        return if (evidence >= maxOf(required, Evidence.Human)) Access.Allowed else Access.Ask
    }

    override fun approvalStep(state: State, event: ApprovalEvent): State? =
        ApprovalLifecycle.next(state, ApprovalLifecycle.moveFor(event))

    private fun seatAccess(policy: OperationSeatPolicy, effect: SafetyClass): Access {
        if (policy.prohibited.any { covers(effect, it) }) return Access.Refused
        return when (GateSpec.seatRules[policy.mode.ordinal]) {
            SeatRule.All -> Access.Allowed

            SeatRule.ReadOnly -> if (effect == SafetyClass.ReadOnly) Access.Allowed else Access.Refused

            SeatRule.Ceilings -> when {
                covers(policy.allow, effect) -> Access.Allowed
                covers(policy.ask, effect) -> Access.Ask
                else -> Access.Refused
            }
        }
    }
}
