package dev.shibasis.reaktor.work.graph.resources

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.DecisionRule
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.OPEN
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.commitmentExpired
import dev.shibasis.reaktor.work.graph.effectiveRights
import dev.shibasis.reaktor.work.graph.refuse
import dev.shibasis.reaktor.work.graph.within

internal fun View.paymentEscrow(payment: WorkId): Pair<WorkId, Uses>? =
    incident(payment).firstNotNullOfOrNull { id ->
        val use = snapshot[id] as? Uses ?: return@firstNotNullOfOrNull null
        if (use.commitment == payment && use.escrow != null) id to get<Uses>(id) else null
    }

private fun View.validateDisposition(
    hold: WorkId,
    use: Uses,
    allocation: Allocation,
    actor: WorkId,
    source: WorkId,
    voted: Boolean,
) {
    if (use.disposition != null) refuse(hold, "this hold has already settled")
    if (!allocation.conserves(use.amount)) refuse(hold, "the disposition must account for every reserved unit")
    val grant = get<Grants>(source)
    val rights = effectiveRights(source, grant)
    allocation.recipient?.let { recipient ->
        val target = get<Actor>(recipient)
        if (!snapshot.within(target.scope, grant.over)) refuse(recipient, "recipient outside the grant")
    }
    val escrow = use.escrow
    if (escrow == null) {
        if (source != use.authority || Right.RESERVE !in rights) refuse(hold, "the reserving grant must settle")
        val state = get<Commits>(use.commitment).state
        if (allocation.debit > 0 && (now !in use.from until use.until || state !in OPEN && state != State.VIOLATED)) {
            refuse(hold, "only a live reservation can be spent")
        }
        return
    }
    if (allocation.recipient != null && allocation.recipient != escrow.beneficiary) {
        refuse(hold, "escrow is payable only to its beneficiary")
    }
    if (!voted && grant.rule != DecisionRule.Authority) refuse(hold, "this grant requires a governing decision")
    val arbiter = actor == escrow.arbiter && Right.ACCEPT in rights
    val beneficiary = actor == escrow.beneficiary && Right.DECIDE in rights
    if (source == Store.ENGINE_GRANT || arbiter) return
    if (!beneficiary || allocation.consumed != 0L) refuse(hold, "only the beneficiary or arbiter may dispose of escrow")
    if (allocation.transferred > 0 && get<Commits>(escrow.work).state != State.DISCHARGED) {
        refuse(hold, "the work has not been accepted")
    }
    val payment = get<Commits>(use.commitment)
    if (allocation.transferred > 0 &&
        payment.terms.commercialPolicy?.requireVerifiedSettlement == true &&
        accepted(payment.terms) != Truth.HOLDS
    ) {
        refuse(hold, "commercial escrow transfer requires a verified settlement receipt")
    }
}

internal fun View.disposition(
    id: WorkId,
    use: Uses,
    allocation: Allocation,
    actor: WorkId,
    source: WorkId,
    voted: Boolean = false,
): Uses {
    validateDisposition(id, use, allocation, actor, source, voted)
    return use.copy(disposition = Disposition(allocation, actor, source, now))
}

internal fun Party.buildSettlement(
    view: View,
    id: WorkId,
    verb: String,
    allocate: (Long) -> Allocation,
): Patch {
    val use = view.get<Uses>(id)
    val allocation = allocate(use.amount)
    val settled = view.disposition(id, use, allocation, actor, grant)
    val writes = mutableMapOf<WorkId, Element>(id to settled)
    if (use.escrow != null) {
        val payment = view.get<Commits>(use.commitment)
        if (payment.state in OPEN) {
            val expired = view.commitmentExpired(payment, view.now)
            val state = when {
                expired && payment.state == State.PROPOSED -> State.DECLINED
                expired -> State.VIOLATED
                allocation.transferred == use.amount -> State.DISCHARGED
                else -> State.RELEASED
            }
            val reason = if (expired) "escrow settled after deadline" else "escrow settled"
            writes[use.commitment] = payment.close(state, view.now, reason)
        }
    }
    return Patch(verb, writes, commitment = use.commitment, cites = listOf(id)).asVerb()
}
