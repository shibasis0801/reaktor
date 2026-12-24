package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.spine.GrantAttenuationReason
import dev.shibasis.reaktor.work.graph.spine.GrantAttenuationRequest
import dev.shibasis.reaktor.work.graph.spine.V3Spine
import dev.shibasis.reaktor.work.graph.spine.toRightsMask

/** Every link is read so revocation, expiry and changing credentials invalidate descendants immediately. */
fun View.grantLive(id: WorkId): Boolean = blockedGrant(id) == null

internal fun View.blockedGrant(id: WorkId, readScope: WorkId? = null): WorkId? {
    var current: WorkId? = id
    val seen = HashSet<WorkId>()
    while (current != null) {
        if (!seen.add(current)) return current
        val grant = read(current) as? Grants ?: return current
        if (!grant.live(now)) return current
        if (readScope != null && !snapshot.permitsRead(current, grant, readScope)) return current
        val condition = grant.condition
        if (condition != null && !holds(condition)) return condition
        current = grant.parent
    }
    return null
}

/** Reparenting a scope can move a delegated grant beyond its issuer after admission. */
private fun Snapshot.permitsRead(id: WorkId, grant: Grants, scope: WorkId): Boolean =
    grant.review == null && Right.READ in effectiveRights(id, grant) && within(scope, grant.over)

fun Snapshot.grantLive(
    id: WorkId,
    now: Long,
    rules: Rules = Rules.NONE,
): Boolean = View(this, now, rules = rules).grantLive(id)

internal fun effectiveRights(source: WorkId, grant: Grants): Set<Right> =
    if (source == Store.ENGINE_GRANT) Right.entries.toSet() else grant.rights

internal fun View.eligibleToAttest(
    proposition: WorkId,
    target: Proposition?,
    source: WorkId,
    grant: Grants,
    actor: WorkId,
): Boolean {
    if (target == null || actor != grant.grantee || !snapshot.within(target.scope, grant.over)) return false
    val rights = effectiveRights(source, grant)
    val active = incident(proposition).mapNotNull { id ->
        if (snapshot[id] !is Commits) return@mapNotNull null
        (read(id) as? Commits)?.takeIf {
            it.state in LIVE && it.consented && it.terms.consequent == proposition
        }
    }
    if (active.isNotEmpty() && active.all { it.terms.verificationPool.isNotEmpty() } &&
        active.none { actor in it.terms.verificationPool }
    ) return false
    val policy = target.evidencePolicy
    if (policy != null) {
        return policy.verifier == actor && target.verifiers == setOf(actor) &&
            (target.query as QueryExpr.Attested).proposition == proposition &&
            Right.ATTEST in rights && snapshot.within(target.scope, grant.over) &&
            read(actor) is Actor && (actor == Store.ENGINE || snapshot.creator(actor) == Store.ENGINE)
    }
    if (target.verifiers.isNotEmpty()) return Right.ATTEST in rights && actor in target.verifiers
    if (Right.ATTEST in rights) return true
    if (Right.WRITE !in rights || active.any { it.terms.verificationPool.isNotEmpty() }) return false
    // Legacy debtors can submit evidence for their own active, unpooled obligation.
    return incident(proposition).any { id ->
        val commitment = read(id) as? Commits ?: return@any false
        commitment.state == State.ACTIVE && commitment.debtor == actor &&
            commitment.authority == source && commitment.terms.consequent == proposition
    }
}

private fun View.remaining(grant: WorkId, resource: WorkId, budget: Long): Long {
    var remaining = (budget - snapshot.spent(grant, resource)).coerceAtLeast(0)
    for (id in snapshot.childGrants(grant)) {
        val child = snapshot[id] as Grants
        val charged = if (child.live(now)) child.budget[resource] ?: 0 else snapshot.descendantSpend(id, resource)
        remaining -= minOf(charged, remaining)
        if (remaining == 0L) return 0
    }
    return remaining
}

private fun Snapshot.childGrants(parent: WorkId): Sequence<WorkId> =
    incident(parent).asSequence().filter { (get(it) as? Grants)?.parent == parent }

private fun Snapshot.descendantSpend(grant: WorkId, resource: WorkId): Long {
    var total = 0L
    val pending = ArrayDeque(listOf(grant))
    val seen = HashSet<WorkId>()
    while (pending.isNotEmpty()) {
        val current = pending.removeFirst()
        if (!seen.add(current)) continue
        total += minOf(Long.MAX_VALUE - total, spent(current, resource))
        childGrants(current).forEach(pending::addLast)
    }
    return total
}

internal fun validateScopes(writes: Map<WorkId, Element>, at: Snapshot) {
    for ((id, element) in writes) {
        if (element !is Scope) continue
        var current: WorkId? = element.parent
        val seen = hashSetOf(id)
        while (current != null) {
            if (!seen.add(current)) throw Refusal(Witness(Clause.AUTHORITY, id, reason = "scope parent cycle"))
            val parent = (writes[current] ?: at[current]) as? Scope ?: refuse(current, "scope parent is not a scope")
            current = parent.parent
        }
    }
}

internal fun validateReservation(use: Uses) {
    if (V3Spine.select().validateHold(use.amount, use.from, use.until)) return
    if (use.amount <= 0) refuse(use.resource, "a hold amount must be positive")
    refuse(use.resource, "a hold needs from < until")
}

internal fun capacityRefusal(
    view: View,
    sub: Submission,
    writes: Map<WorkId, Element>,
    grant: Grants,
): Witness? {
    if (writes.values.none { it is Uses || it is Resource || it is Grants }) return null
    val created = writes.asSequence().filter { (id, _) -> view.snapshot[id] == null }.map { it.value }.toList()
    val demand = created.filterIsInstance<Uses>().groupBy { it.resource }
    val resources = writes.filterValues { it is Resource }.keys +
        writes.values.filterIsInstance<Uses>().map { it.resource }
    for (resource in resources) {
        val uses = demand[resource].orEmpty()
        val refusal = resourceRefusal(view, sub, writes, resource, uses, grant)
        if (refusal != null) return refusal
    }
    return budgetRefusal(view, sub.grant, grant, demand, created.filterIsInstance<Grants>(), writes)
}

private fun resourceRefusal(
    view: View,
    sub: Submission,
    writes: Map<WorkId, Element>,
    resource: WorkId,
    uses: List<Uses>,
    grant: Grants,
): Witness? {
    if (uses.isNotEmpty() && Right.RESERVE !in effectiveRights(sub.grant, grant)) {
        return Witness(Clause.AUTHORITY, resource, reason = "${sub.grant} cannot reserve")
    }
    val capacity = ((writes[resource] ?: view.snapshot[resource]) as? Resource)?.capacity
    if (capacity == null ||
        capacity < 0
    ) {
        return Witness(Clause.VALIDITY, resource, reason = "invalid resource capacity")
    }
    var remaining: Long = capacity
    val held = ArrayList<Uses>()
    val ids = view.snapshot.holdsOn(resource) + writes.keys.filter { view.snapshot[it] == null && writes[it] is Uses }
    for (id in ids) {
        val use = (writes[id] ?: view.snapshot[id]) as? Uses ?: continue
        if (use.resource != resource) continue
        val debit = use.disposition?.allocation?.debit ?: 0L
        if (debit > remaining) return Witness(Clause.AUTHORITY, resource, reason = "settlement exceeds capacity")
        remaining -= debit
        val state = ((writes[use.commitment] ?: view.snapshot[use.commitment]) as? Commits)?.state
        if (use.held(state, sub.now) || view.snapshot[id] == null && use.disposition == null) held += use
    }
    if (held.isNotEmpty() && exceedsCapacity(held, held.minOf { it.from }, held.maxOf { it.until }, remaining)) {
        return Witness(Clause.AUTHORITY, resource, reason = "$resource lacks free units")
    }
    return null
}

private fun budgetRefusal(
    view: View,
    source: WorkId,
    grant: Grants,
    uses: Map<WorkId, List<Uses>>,
    grants: List<Grants>,
    writes: Map<WorkId, Element>,
): Witness? {
    val grantsToCharge = grants.filter { it.parent == source && source != Store.ENGINE_GRANT }
    val budgets = grantsToCharge.flatMap { it.budgets }.groupBy { it.resource }
    for (resource in uses.keys + budgets.keys) {
        val charges = uses[resource].orEmpty().map { it.disposition?.allocation?.debit ?: it.amount } +
            budgets[resource].orEmpty().map { it.amount }
        var remaining = view.remaining(source, resource, grant.budget[resource] ?: 0)
        for ((id, update) in writes) {
            if (update !is Uses || update.authority != source || update.resource != resource) continue
            val old = view.snapshot[id] as? Uses ?: continue
            val state = (view.snapshot[old.commitment] as? Commits)?.state
            val released = (old.charged(state) - update.charged(state)).coerceAtLeast(0L)
            remaining += minOf(Long.MAX_VALUE - remaining, released)
        }
        for (charge in charges) {
            if (charge >
                remaining
            ) {
                return Witness(Clause.AUTHORITY, resource, reason = "$source has no budget left on $resource")
            }
            remaining -= charge
        }
    }
    return null
}

internal class GrantIssuance(private val view: View, private val source: WorkId) {
    fun patch(id: WorkId, child: Grants): Patch {
        checkStructure(child, view.get(source))
        view.get<Actor>(child.grantee)
        view.get<Scope>(child.over)
        when (val rule = child.rule) {
            DecisionRule.Authority -> Unit
            is DecisionRule.Quorum -> {
                if (rule.needed !in 1..rule.members.size || child.grantee !in rule.members) {
                    refuse(id, "a voting grant requires a member and a reachable quorum")
                }
                rule.members.forEach { view.get<Actor>(it) }
            }
            is DecisionRule.Veto -> {
                if (child.grantee !in rule.holders) refuse(id, "a veto grant requires a named holder")
                rule.holders.forEach { view.get<Actor>(it) }
            }
        }
        for ((resource, amount) in child.budget) {
            if (amount < 0) refuse(resource, "a child budget cannot be negative")
            val target = view.get<Resource>(resource)
            if (!view.snapshot.within(target.scope, child.over)) {
                refuse(resource, "a child budget reaches outside the granted scope")
            }
        }
        return Patch("grant", mapOf(id to child)).asVerb()
    }

    private fun checkStructure(child: Grants, parent: Grants) {
        val effectiveParentRights = effectiveRights(source, parent)
        val request = GrantAttenuationRequest(
            parentRightsMask = effectiveParentRights.toRightsMask(),
            childRightsMask = child.rights.toRightsMask(),
            parentLive = true,
            scopeWithin = view.snapshot.within(child.over, parent.over),
            parentRuleIsAuthority = parent.rule == DecisionRule.Authority,
            rulesEqual = child.rule == parent.rule,
            parentExpiry = parent.expiry,
            childExpiry = child.expiry,
        )
        when (val reason = V3Spine.select().checkGrantAttenuation(request).reason) {
            GrantAttenuationReason.OK -> Unit
            GrantAttenuationReason.RIGHTS_ESCALATION -> refuse(source, "a grant cannot pass on rights it lacks")
            GrantAttenuationReason.SCOPE_ESCAPE -> refuse(child.over, "a grant cannot reach beyond its own scope")
            GrantAttenuationReason.EXPIRY_ESCALATION -> refuse(source, "a grant cannot outlive its source")
            GrantAttenuationReason.RULE_RELAXATION -> refuse(source, "a grant cannot relax its source decision rule")
            else -> error("Unexpected structural grant refusal $reason")
        }
    }
}

/** Acting for a principal is one hop and must cover the object of this particular verb. */
internal fun View.represents(actor: WorkId, principal: WorkId?, scope: WorkId): Boolean {
    if (principal == null) return false
    if (actor == principal) return true
    reads.add(principal.dependents)
    return snapshot.delegationsOf(principal).any { id ->
        val delegation = read(id) as? Grants ?: return@any false
        delegation.grantor == principal && delegation.grantee == actor && Right.ACT_FOR in delegation.rights &&
            snapshot.within(scope, delegation.over) && grantLive(id)
    }
}

private fun View.votes(choice: WorkId): List<Pair<WorkId, Decides>> =
    incident(choice).mapNotNull { id ->
        (snapshot[id] as? Decides)?.takeIf { it.choice == choice }?.let { id to it }
    }

private fun View.liveVote(decision: Decides, scope: WorkId): Grants? {
    val source = read(decision.authority) as? Grants ?: return null
    if (source.grantee != decision.decider || !snapshot.within(scope, source.over)) return null
    if (Right.DECIDE !in effectiveRights(decision.authority, source) || !grantLive(decision.authority)) return null
    return source
}

private fun View.hasQuorum(
    vote: Decides,
    rule: DecisionRule.Quorum,
    votes: List<Pair<WorkId, Decides>>,
): Boolean {
    val superseded = votes.mapNotNullTo(HashSet()) { it.second.supersedes }
    vote.supersedes?.let { superseded.add(it) }
    val members = hashSetOf(vote.decider)
    for ((id, other) in votes) {
        if (id in superseded || other.decider !in rule.members) continue
        if (other.stance != vote.stance || other.party != vote.party || other.considered != vote.considered) continue
        if (liveVote(other, vote.scope)?.rule == rule) members.add(other.decider)
    }
    return members.size >= rule.needed
}

/** The commitment's rule, or the first governing ballot, cannot be weakened by switching grants. */
internal fun View.authorizeVote(vote: Decides, source: Grants, target: Element): Boolean {
    fun deny(reason: String): Nothing = throw Refusal(Witness(Clause.AUTHORITY, vote.choice, reason = reason))
    if (!snapshot.within(target.scope, source.over)) deny("decision target lies outside the grant")
    if (Right.DECIDE !in effectiveRights(vote.authority, source)) deny("decisions require DECIDE")
    val votes = votes(vote.choice)
    if (vote.supersedes != null && votes.any { it.second.supersedes == vote.supersedes }) {
        deny("a superseded decision cannot be replaced twice")
    }
    val rule = source.rule
    if (rule is DecisionRule.Veto) {
        if (target is Commits || vote.decider !in rule.holders || vote.stance !in setOf(Stance.VETO, Stance.PERMIT)) {
            deny("a veto holder can only veto or withdraw a veto")
        }
        return true
    }
    if (vote.stance == Stance.VETO) deny("a veto needs a veto grant")
    val governing = (target as? Commits)?.let { (read(it.authority) as? Grants)?.rule as? DecisionRule.Quorum }
        ?: votes.firstNotNullOfOrNull { (_, prior) -> (read(prior.authority) as? Grants)?.rule as? DecisionRule.Quorum }
    if (governing != null && rule != governing) deny("decision must follow the governing quorum")
    if (rule !is DecisionRule.Quorum) return true
    if (vote.decider !in rule.members || rule.needed !in 1..rule.members.size) deny("invalid quorum vote")
    if (votes.any { (_, old) -> old.stance == Stance.ADOPT && (read(old.authority) as? Grants)?.rule != rule }) {
        deny("a choice cannot mix adoption rules")
    }
    return hasQuorum(vote, rule, votes)
}

internal fun View.permitted(id: WorkId, holder: WorkId, commitment: Commits, actor: WorkId): Boolean {
    val vote = read(id) as? Decides ?: return false
    if (vote.choice != holder || vote.stance != Stance.PERMIT || vote.party != actor) return false
    if (!represents(vote.decider, commitment.creditor, commitment.scope)) return false
    val rule = liveVote(vote, commitment.scope)?.rule ?: return false
    val votes = votes(holder)
    if (votes.any { it.second.supersedes == id }) return false
    return rule == DecisionRule.Authority || rule is DecisionRule.Quorum && hasQuorum(vote, rule, votes)
}

/** Check the debtor's effective grant on acquisition, including a conditional activation or lease expansion. */
internal fun View.leaseAuthority(
    prior: Commits?,
    next: Commits,
    writes: Map<WorkId, Element>,
): String? {
    if (next.state !in OPEN || next.terms.lease.isEmpty()) return null
    if (prior?.terms == next.terms && prior.state == next.state && prior.authority == next.authority) return null
    val parent = next.parent?.let { writes[it] ?: snapshot[it] } as? Commits
    if (next.parent != null && parent?.terms?.lease?.containsAll(next.terms.lease) != true) {
        return "a delegated lease exceeds its parent"
    }
    val source = (writes[next.authority] ?: snapshot[next.authority]) as? Grants ?: return "missing lease authority"
    for (id in next.terms.lease) {
        val target = writes[id] ?: snapshot[id] ?: return "unknown lease target"
        if (!snapshot.within(target.scope, next.scope) || !snapshot.within(target.scope, source.over)) {
            return "lease target outside the authorized scope"
        }
    }
    if (next.state in LIVE && (
            Right.WRITE !in effectiveRights(next.authority, source) || !grantLive(next.authority) ||
                !represents(source.grantee, next.debtor, next.scope)
            )
    ) {
        return "a live lease requires live WRITE authority"
    }
    return null
}

internal fun View.canExercise(commitment: Commits, actor: WorkId): Boolean {
    val grant = read(commitment.authority) as? Grants ?: return false
    return Right.WRITE in effectiveRights(commitment.authority, grant) && grantLive(commitment.authority) &&
        represents(grant.grantee, commitment.debtor, commitment.scope) &&
        represents(actor, commitment.debtor, commitment.scope)
}
