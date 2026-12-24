package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.privacy.DigestTombstone

internal fun Element.references(): Set<WorkId> = buildSet {
    add(scope)
    addAll(ends())
    when (val element = this@references) {
        is Proposition -> {
            addAll(element.query.references())
            addAll(element.verifiers)
        }

        is Attests -> {
            element.provenance?.let { add(it.authority) }
            element.authority?.let { add(it) }
        }

        is Record -> {
            add(element.source)
            (element.payload as? DigestTombstone)?.let { add(it.target) }
        }

        is Commits -> {
            add(element.proposer)
            element.blockedAtExpiry?.let { add(it) }
            addAll(element.terms.verificationPool)
            listOfNotNull(
                element.parent, element.respondsTo, element.terms.arbiter, element.terms.standingAward,
            ).forEach {
                add(it)
            }
            addAll(element.delegates)
            addAll(element.escalation?.to.orEmpty())
            element.pending?.let { amendment ->
                val terms = amendment.terms
                addAll(
                    listOfNotNull(
                        terms.debtor, terms.creditor, terms.consequent, terms.antecedent,
                        terms.acceptance, terms.arbiter, terms.standingAward,
                    )
                )
                terms.followUp?.let { add(it) }
                terms.obligations.forEach { add(it.proposition) }
                addAll(terms.lease)
                addAll(terms.verificationPool)
                addAll(amendment.consents)
            }
        }

        is Grants -> when (val rule = element.rule) {
            DecisionRule.Authority -> Unit
            is DecisionRule.Quorum -> addAll(rule.members)
            is DecisionRule.Veto -> addAll(rule.holders)
        }

        else -> Unit
    }
}

private fun QueryExpr.references(): List<WorkId> = when (this) {
    is QueryExpr.Const -> emptyList()
    is QueryExpr.All -> items.flatMap { it.references() }
    is QueryExpr.AnyOf -> items.flatMap { it.references() }
    is QueryExpr.Not -> expr.references()
    is QueryExpr.Quorum -> items.flatMap { it.references() }
    is QueryExpr.Holds -> listOf(proposition)
    is QueryExpr.CommitmentState -> listOf(commitment)
    is QueryExpr.Attested ->
        listOfNotNull(proposition, policy?.subject, policy?.verifier, report?.commitment) + verificationPool
    is QueryExpr.Decided -> listOf(choice)
    is QueryExpr.Rule -> subjects
    is QueryExpr.SettlementVerified -> listOf(subject)
}

private fun Snapshot.closed(id: WorkId, element: Element, cutoff: Long): Boolean = when (element) {
    is Commits -> element.state !in OPEN && element.closedAt?.let { it <= cutoff } == true

    is Uses -> {
        val commitment = this[element.commitment] as? Commits
        val stillSpent = commitment?.state !in WITHDRAWN && retainsBudget(element.authority, cutoff)
        val stillHeld = commitment?.state == State.VIOLATED && element.until > cutoff
        val disposition = element.disposition
        when {
            disposition != null -> disposition.at <= cutoff && disposition.allocation.debit == 0L
            element.escrow != null -> false
            else -> !stillSpent && !stillHeld &&
                (element.until <= cutoff || commitment?.let { closed(element.commitment, it, cutoff) } == true)
        }
    }

    is Grants -> id != Store.ENGINE_GRANT && (
        element.expiry <= cutoff && element.expiry != NEVER ||
            element.revoked && revokedAt(id)?.let { it <= cutoff } == true
        )

    is Record -> element.payload == null && element.at <= cutoff

    is Scope -> element.parent != null && element.parent != ROOT

    is Actor -> element.role in setOf(ActorRole.SERVICE, ActorRole.AGENT) && element.scope != ROOT

    is Resource -> element.scope != ROOT

    is Contributes -> listOf(element.part, element.whole).all { target ->
        val entry = this[target]
        entry !is Commits || closed(target, entry, cutoff)
    }

    is Proposition, is Subject, is Attests, is Withdraws, is Decides, is TransitionEdge -> true

    else -> false
}

private fun Snapshot.retainsBudget(authority: WorkId, cutoff: Long): Boolean {
    var id: WorkId? = authority
    val seen = HashSet<WorkId>()
    while (id != null && id != Store.ENGINE_GRANT && seen.add(id)) {
        val grant = this[id] as? Grants ?: return false
        if (grant.live(cutoff)) return true
        id = grant.parent
    }
    return false
}

private fun QueryExpr.evidenceTargets(): List<Pair<WorkId, Family>> = when (this) {
    is QueryExpr.All -> items.flatMap { it.evidenceTargets() }
    is QueryExpr.AnyOf -> items.flatMap { it.evidenceTargets() }
    is QueryExpr.Not -> expr.evidenceTargets()
    is QueryExpr.Quorum -> items.flatMap { it.evidenceTargets() }
    is QueryExpr.Attested -> listOf(proposition to Family.ATTESTS)
    is QueryExpr.Decided -> listOf(choice to Family.DECIDES)
    else -> emptyList()
}

private fun Snapshot.referrers(id: WorkId): Set<WorkId> {
    val evidence = when (val entry = this[id]) {
        is Attests -> entry.proposition to Family.ATTESTS
        is Decides -> entry.choice to Family.DECIDES
        else -> null
    }
    val readers = evidence?.let { (target, _) ->
        (referencesTo(target) + target).filter {
            evidence in
                (this[it] as? Proposition)?.query?.evidenceTargets().orEmpty()
        }
    }.orEmpty()
    return referencesTo(id) + guardsOf(id.predicate) + guardsOf(id.dependents) + readers
}

private fun Snapshot.dependencies(id: WorkId): Set<WorkId> {
    val entry = this[id]
    val evidence = (entry as? Proposition)?.query?.evidenceTargets().orEmpty().flatMap { (target, family) ->
        incident(target).filter { this[it]?.family == family }
    }
    return entry?.references().orEmpty() + observedBy(id).map { it.id } + evidence
}

fun Snapshot.retirable(roots: Set<WorkId>, closedBefore: Long): Set<WorkId> =
    retirable(roots, closedBefore, elements().mapTo(HashSet()) { it.first })

fun Snapshot.hasExternalReferences(region: Set<WorkId>, targets: Set<WorkId> = region): Boolean =
    targets.any { id -> referrers(id).any { it !in region } }

fun Snapshot.retirable(roots: Set<WorkId>, closedBefore: Long, region: Set<WorkId>): Set<WorkId> {
    val remaining = region.filterTo(LinkedHashSet()) { id ->
        id !in roots && this[id]?.let { closed(id, it, closedBefore) } == true
    }
    val retained = ArrayDeque(remaining.filter { id -> referrers(id).any { it !in remaining } })
    while (retained.isNotEmpty()) {
        val id = retained.removeFirst()
        if (remaining.remove(id)) dependencies(id).filterTo(retained) { it in remaining }
    }
    return remaining
}

internal fun Snapshot.requireRetirement(ids: Set<WorkId>, now: Long) {
    for (id in ids) {
        val element = this[id] ?: refuse(id, "$id does not exist")
        if (!closed(id, element, now)) refuse(id, "$id has no closed history to retire")
        val survivor = referrers(id).firstOrNull { it !in ids }
        if (survivor != null) refuse(id, "$id is still referenced by $survivor")
    }
}
