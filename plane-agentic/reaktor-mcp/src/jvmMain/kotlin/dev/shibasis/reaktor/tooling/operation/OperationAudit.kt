package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.SafetyClass

internal class OperationAudit(
    private val authority: OperationAuthority,
    private val invocation: Invocation,
    private val catalog: CatalogEntry,
) {
    private val started = System.nanoTime()
    private var verdict: ModelVerdict? = null

    fun enforcedRefusal(effect: SafetyClass): Outcome.Refused? {
        verdict = runCatchingCancellable {
            authority.model?.decide(invocation.caller, catalog.provider, catalog.id)
        }.getOrNull()
        return verdict?.takeIf { it.enforced && !it.allowed }?.let { Outcome.Refused(effect, it.rule) }
    }

    fun record(outcome: Outcome, call: BoundCall? = null, admission: Admission.Allowed? = null): Outcome {
        val (label, detail) = when (outcome) {
            is Outcome.Completed -> "ok" to null
            is Outcome.Refused -> "refused" to outcome.reason
            is Outcome.Failed -> "failed" to outcome.message
            is Outcome.Denied -> "denied" to outcome.approval
            is Outcome.ApprovalRequired -> "approval-required" to outcome.approval
        }
        val context = listOfNotNull(
            call?.effect?.name, "superadmin policy".takeIf { admission?.superadmin == true },
            admission?.approval?.let { "approval ${it.id} by ${it.decidedBy}" }, detail
        )
        authority.log?.record(
            catalog.provider, catalog.id.value, invocation.arguments, (System.nanoTime() - started) / 1_000_000,
            label, context.joinToString("; ").takeIf(String::isNotEmpty), invocation.caller, verdict?.record,
        )
        return outcome
    }
}
