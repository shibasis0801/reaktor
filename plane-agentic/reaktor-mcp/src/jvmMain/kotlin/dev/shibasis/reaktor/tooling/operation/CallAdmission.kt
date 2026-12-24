package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval
import dev.shibasis.reaktor.tooling.mcp.door.DoorApprovalBinding
import dev.shibasis.reaktor.tooling.mcp.door.DoorDecision
import dev.shibasis.reaktor.tooling.mcp.door.MandatoryProductionRedList
import dev.shibasis.reaktor.tooling.mcp.door.SeatPolicy

internal sealed interface Admission {
    data class Allowed(
        val approval: DoorApproval? = null,
        val proof: CallerProof = CallerProof.UnsignedAgent,
        val superadmin: Boolean = false,
    ) : Admission

    data class Stopped(val outcome: Outcome) : Admission
}

internal class CallAdmission(
    private val authority: OperationAuthority,
    private val call: BoundCall,
    private val entry: OperationGate.Entry,
    private val receipts: CallReceipts,
) {
    private val caller = call.invocation.caller
    private val catalog = entry.catalog

    suspend fun decide(proof: CallerProof): Admission {
        val seat = authority.policy.seat(caller.seat)
        if (MandatoryProductionRedList.requiresPresence(call.action)) return production(seat, proof)
        val ownPlan = runCatchingCancellable {
            entry.rules.ownPlan(call.invocation.arguments, caller)
        }.getOrDefault(false)
        return when (val decision = call.decide(seat, ownPlan)) {
            DoorDecision.Allowed -> Admission.Allowed(superadmin = seat.superadmin)
            is DoorDecision.Refused -> stopped(decision.reason)
            is DoorDecision.Ask -> review()
        }
    }

    private suspend fun production(seat: SeatPolicy, proof: CallerProof): Admission {
        val request = ProductionPresence.binding(call, catalog)
        val binding = binding()
        denied(binding)?.let { return it }
        val policy = seat.operationPolicy()
        return when (policy.authorize(request, proof, authority.presenceVerifier)) {
            Access.Refused -> stopped("this seat may not cause ${call.effect.name}")
            Access.Ask -> challenge(binding, request.bindingDigest)
            Access.Allowed -> Admission.Allowed(authority.approvals?.spend(binding, receipts.approvalStart()), proof)
        }
    }

    private suspend fun review(): Admission {
        val binding = binding()
        val approval = authority.approvals?.spend(binding, receipts.approvalStart())
        return approval?.let { Admission.Allowed(approval = it) } ?: challenge(binding)
    }

    private suspend fun challenge(binding: DoorApprovalBinding, proofBinding: String? = null): Admission {
        val approvals = authority.approvals
            ?: return stopped("${call.effect.name} needs a person's approval and this host cannot ask for one")
        denied(binding)?.let { return it }
        val before = approvals.waiting().mapTo(hashSetOf(), DoorApproval::id)
        val waiting = approvals.request(binding)
        if (waiting.id !in before) runCatchingCancellable { authority.onApprovalNeeded(waiting) }
        return Admission.Stopped(
            Outcome.ApprovalRequired(
                waiting.id, call.effect, waiting.expiresAtEpochMillis,
                confirmationPhrase = waiting.confirmationPhrase, proofBinding = proofBinding,
            )
        )
    }

    private fun binding(): DoorApprovalBinding = DoorApprovalBinding(
        caller.seat, catalog.provider, catalog.id.value, call.effect,
        call.invocation.arguments, call.review.phrase, caller,
    )

    private suspend fun denied(binding: DoorApprovalBinding): Admission.Stopped? =
        authority.approvals?.denied(binding)?.let { Admission.Stopped(Outcome.Denied(it.id, it.decidedBy)) }

    private fun stopped(reason: String) = Admission.Stopped(Outcome.Refused(call.effect, reason))
}
