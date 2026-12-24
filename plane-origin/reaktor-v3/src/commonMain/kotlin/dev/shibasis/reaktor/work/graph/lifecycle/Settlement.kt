package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Amendment
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.LIVE
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.accept
import dev.shibasis.reaktor.work.graph.commercial.DefectReference
import dev.shibasis.reaktor.work.graph.commitmentExpired
import dev.shibasis.reaktor.work.graph.effectiveRights
import dev.shibasis.reaktor.work.graph.expired
import dev.shibasis.reaktor.work.graph.grantLive
import dev.shibasis.reaktor.work.graph.refuse
import dev.shibasis.reaktor.work.graph.represents
import dev.shibasis.reaktor.work.graph.resources.Allocation
import dev.shibasis.reaktor.work.graph.resources.disposition
import dev.shibasis.reaktor.work.graph.resources.paymentEscrow
import dev.shibasis.reaktor.work.graph.within

internal class Settlement(
    private val view: View,
    private val actor: WorkId,
    private val grant: WorkId,
    private val authority: Grants,
) {
    private val rights get() = effectiveRights(grant, authority)

    fun settle(
        id: WorkId,
        commitment: Commits,
        stance: Stance,
        considered: List<WorkId>,
        now: Long,
    ): Map<WorkId, Element> {
        if (view.commitmentExpired(commitment, now)) refuse(id, "cannot decide an expired commitment")
        val creditor = view.represents(actor, commitment.creditor, commitment.scope)
        if (stance == Stance.PERMIT && creditor) return emptyMap()
        return if (commitment.state == State.PROPOSED) {
            proposed(id, commitment, stance, considered, now)
        } else {
            review(id, commitment, stance, considered, now)
        }
    }

    private fun proposed(
        id: WorkId,
        commitment: Commits,
        stance: Stance,
        considered: List<WorkId>,
        now: Long,
    ): Map<WorkId, Element> {
        val creditor = view.represents(actor, commitment.creditor, commitment.scope)
        return when {
            stance == Stance.ADOPT && (creditor || standingAward(commitment)) -> award(id, commitment, considered, now)

            stance == Stance.REJECT && creditor -> {
                mapOf(id to commitment.close(State.DECLINED, now, "rejected by the creditor"))
            }

            else -> refuse(id, "$actor cannot $stance $id while it is ${commitment.state}")
        }
    }

    private fun review(
        id: WorkId,
        commitment: Commits,
        stance: Stance,
        considered: List<WorkId>,
        now: Long,
    ): Map<WorkId, Element> {
        val reviewing = reviewing(id, commitment, now)
        val policy = commitment.terms.commercialPolicy
        return when {
            stance == Stance.ADOPT && (reviewing || standingReview(commitment)) -> {
                if (policy != null && commitment.terms.creditorDecides &&
                    view.represents(actor, commitment.debtor, commitment.scope)
                ) {
                    refuse(id, "debtor cannot independently discharge client-controlled work")
                }
                discharge(id, commitment, now)
            }

            stance == Stance.REJECT && reviewing && commitment.inReview -> {
                if (policy?.requireDefectCitation == true) {
                    refuse(id, "commercial rejection requires criterion-cited typed defect references")
                }
                if (considered.isEmpty()) refuse(id, "a rejection cites the defects it found")
                mapOf(id to commitment.resumeAfterReview(now))
            }

            else -> refuse(id, "$actor cannot $stance $id while it is ${commitment.state}")
        }
    }

    fun rejectWithDefects(
        id: WorkId,
        commitment: Commits,
        defects: List<DefectReference>,
        now: Long,
    ): Map<WorkId, Element> {
        if (view.commitmentExpired(commitment, now)) refuse(id, "cannot reject an expired commitment")
        if (!reviewing(id, commitment, now) || !commitment.inReview) {
            refuse(id, "$actor cannot reject delivery on $id outside review")
        }
        if (defects.isEmpty()) refuse(id, "rejection requires at least one criterion-cited defect")
        val policy = commitment.terms.commercialPolicy
        validateDefects(id, commitment, defects, policy?.acceptanceCriteriaIds.orEmpty())
        val nextRevisionCount = commitment.revisionCount + 1
        if (policy != null && nextRevisionCount > policy.maximumRevisions) {
            val target = commitment.terms.arbiter ?: policy.fallbackArbiter ?: commitment.creditor
            val disputed = commitment.copy(
                lastRejectedRevision = commitment.deliveryRevision,
                revisionCount = nextRevisionCount,
                lastDefects = defects,
                disputeSince = now,
            ).escalate("maximum revisions exceeded", now, setOf(target))
            return mapOf(id to disputed)
        }
        val resumed = commitment.resumeAfterReview(now).copy(
            lastRejectedRevision = commitment.deliveryRevision,
            revisionCount = nextRevisionCount,
            lastDefects = defects,
        )
        return mapOf(id to resumed)
    }

    private fun validateDefects(
        id: WorkId,
        commitment: Commits,
        defects: List<DefectReference>,
        allowedCriteria: Set<String>,
    ) {
        for (defect in defects) {
            if (!defect.isComplete()) refuse(id, "defect reference is missing required fields")
            if (commitment.deliveryRevision > 0L && defect.deliveryRevision != commitment.deliveryRevision) {
                refuse(id, "defect cites stale revision ${defect.deliveryRevision} instead of ${commitment.deliveryRevision}")
            }
            if (allowedCriteria.isNotEmpty() && defect.acceptanceCriterionId !in allowedCriteria) {
                refuse(id, "defect criterion ${defect.acceptanceCriterionId} is outside agreed acceptance scope")
            }
        }
    }

    private fun discharge(id: WorkId, commitment: Commits, now: Long): Map<WorkId, Element> {
        if (view.accepted(commitment.terms) != Truth.HOLDS) {
            refuse(commitment.terms.acceptanceQuery, "the acceptance query of $id does not hold")
        }
        if (commitment.acceptedAt != null) refuse(id, "acceptance is already pending follow-up")
        if (now > commitment.cureEnds) refuse(id, "the cure period has elapsed")
        val closed = view.accept(commitment)
        if (closed.state != State.DISCHARGED) return mapOf(id to closed)
        val (hold, use) = view.paymentEscrow(id) ?: return mapOf(id to closed)
        val payment = Allocation(transferred = use.amount, recipient = commitment.creditor)
        val paid = view.disposition(hold, use, payment, actor, grant, voted = true)
        return mapOf(id to closed, hold to paid)
    }

    private fun reviewing(id: WorkId, commitment: Commits, now: Long): Boolean {
        if (commitment.state != State.ACTIVE) return false
        if (!commitment.inReview && !commitment.terms.creditorDecides) return false
        val creditor = view.represents(actor, commitment.creditor, commitment.scope)
        val arbiter =
            commitment.terms.arbiter?.let { view.represents(actor, it, commitment.scope) && Right.ACCEPT in rights } == true
        val fallbackArbiter = commitment.terms.commercialPolicy?.fallbackArbiter?.let { fallback ->
            commitment.disputeSince != null && now > commitment.disputeEnds &&
                view.represents(actor, fallback, commitment.scope) && Right.ACCEPT in rights
        } == true
        return creditor || arbiter || fallbackArbiter || reviewGrant(id, commitment)
    }

    private fun reviewGrant(id: WorkId, commitment: Commits): Boolean =
        commitment.inReview && authority.review == id && authority.grantor == Store.ENGINE &&
            Right.DECIDE in rights

    private fun standingReview(commitment: Commits): Boolean {
        if (commitment.state !in LIVE) return false
        if (!view.represents(actor, commitment.creditor, commitment.scope) && commitment.terms.creditorDecides) return false
        return standingEditor(commitment)
    }

    private fun standingAward(offer: Commits): Boolean {
        val call = offer.respondsTo?.let { view.read(it) as? Commits } ?: return false
        val debtor = offer.debtor ?: return false
        if (call.state != State.PROPOSED || call.debtor != null) return false
        if (!standingAuthority(call)) return false
        return offer.proposer == debtor && offer.terms == call.terms.copy(debtor = debtor)
    }

    private fun standingAuthority(call: Commits): Boolean =
        call.terms.standingAward == grant && authority.grantor == call.creditor && Right.DECIDE in rights

    fun standingEditor(call: Commits): Boolean {
        val standingId = call.terms.standingAward ?: return false
        val standing = view.read(standingId) as? Grants ?: return false
        if (standing.grantor != call.creditor || standing.over != call.scope) return false
        if (!view.grantLive(standingId) || Right.DECIDE !in standing.rights) return false
        if ((view.read(standing.grantee) as? Actor)?.role != ActorRole.SERVICE) return false
        if (standing.condition?.let(view::holds) == false) return false
        return authority.over == call.scope && Right.WRITE in rights && Right.DECIDE in rights
    }

    private fun award(id: WorkId, commitment: Commits, considered: List<WorkId>, now: Long): Map<WorkId, Element> {
        val writes = mutableMapOf<WorkId, Element>(id to commitment.copy(consented = true))
        val call = commitment.respondsTo ?: return writes
        val open = view.get<Commits>(call)
        if (open.state != State.PROPOSED || open.expired(now)) refuse(call, "the call has closed")
        writes[call] = open.close(State.DECLINED, now, "awarded to $id")
        for (offer in considered - id) {
            val other = view.get<Commits>(offer)
            if (other.respondsTo == call && other.state == State.PROPOSED) {
                writes[offer] = other.close(State.DECLINED, now, "another offer was selected")
            }
        }
        return writes
    }

    private fun successorGrant(id: WorkId, prior: Commits, terms: Terms): WorkId {
        if (terms.debtor == prior.debtor) return prior.authority
        val debtor = terms.debtor ?: refuse(id, "a live commitment needs a debtor")
        if (view.represents(actor, debtor, prior.scope)) return grant
        return view.incident(debtor).firstOrNull { candidate ->
            val source = view.read(candidate) as? Grants ?: return@firstOrNull false
            source.grantee == debtor && view.snapshot.within(prior.scope, source.over) &&
                Right.WRITE in effectiveRights(candidate, source) && view.grantLive(candidate)
        } ?: refuse(id, "the successor needs live authority over the commitment")
    }

    fun amend(c: WorkId, terms: Terms): Patch {
        val x = view.get<Commits>(c)
        if (view.paymentEscrow(c) != null) refuse(c, "the payment terms are pinned by the escrow")
        if (x.terms.commercialPolicy != null &&
            terms.commercialPolicy?.termsDigest != x.terms.commercialPolicy.termsDigest
        ) {
            refuse(c, "commercial terms digest cannot be altered after authorization")
        }
        if (x.state !in
            setOf(State.CONDITIONAL, State.ACTIVE, State.VIOLATED)
        ) {
            refuse(c, "$c cannot be amended while ${x.state}")
        }
        view.get<Actor>(terms.creditor)
        terms.debtor?.let { view.get<Actor>(it) }
        val parties = setOfNotNull(x.creditor, terms.creditor, x.debtor, terms.debtor)
        val mine = parties.filterTo(HashSet()) { view.represents(actor, it, x.scope) }
        if (mine.isEmpty()) refuse(c, "only a party amends $c")
        if (terms.debtor?.let(mine::contains) == true && terms.lease.isNotEmpty() && Right.WRITE !in rights) {
            refuse(c, "consent to a lease requires WRITE")
        }
        val consents = x.pending?.takeIf { it.terms == terms }?.consents.orEmpty() + mine
        return if (!consents.containsAll(parties)) {
            Patch("amend", mapOf(c to x.copy(pending = Amendment(terms, consents))), commitment = c).asVerb()
        } else {
            val state = if (x.state == State.VIOLATED) State.ACTIVE else x.state
            val agreed = x.copy(
                terms = terms, authority = successorGrant(c, x, terms), pending = null, state = state,
                atRisk = false, escalation = null, closedAt = null, blockedAtExpiry = null,
                cureSince = null, acceptedAt = null, nextCheck = NEVER,
            ).let { if (state == State.ACTIVE) it.activate(view.now) else it }
            Patch("amend", mapOf(c to agreed), commitment = c, exempt = setOf(c)).asVerb()
        }
    }
}
