package dev.shibasis.reaktor.work.graph

data class OutcomeStatus(val proposition: WorkId, val statement: String, val weight: Double, val states: Map<State, Int>)

data class Obligation(
    val commitment: WorkId,
    val debtor: WorkId?,
    val creditor: WorkId,
    val consequent: WorkId,
    val temporal: Temporal,
    val deadline: Long,
    val state: State,
    val inReview: Boolean,
    val atRisk: Boolean,
)

data class Attention(val item: WorkId, val decider: WorkId, val why: String, val rank: Double, val dependents: Set<WorkId>)

sealed interface Coupling {
    data class Dependency(val first: WorkId, val then: WorkId) : Coupling
    data class CoDesign(val one: WorkId, val other: WorkId) : Coupling
}

fun Snapshot.adopted(proposition: WorkId): Boolean {
    val decisions = incident(proposition).mapNotNull { id ->
        (get(id) as? Decides)?.takeIf { it.choice == proposition }?.let { id to it }
    }
    val superseded = decisions.mapNotNullTo(HashSet()) { it.second.supersedes }
    val standing = decisions.filter { it.first !in superseded }.map { it.second }
    return adoption(standing) { (get(it.authority) as? Grants)?.rule ?: DecisionRule.Authority }
}

internal fun Snapshot.parts(): Map<WorkId, List<WorkId>> =
    all<Contributes>().map { it.second }.groupBy({ it.whole }, { it.part })

internal fun closure(root: WorkId, next: (WorkId) -> Iterable<WorkId>): Set<WorkId> {
    val seen = linkedSetOf(root)
    val stack = ArrayDeque(listOf(root))
    while (stack.isNotEmpty()) for (item in next(stack.removeLast())) if (seen.add(item)) stack.addLast(item)
    return seen
}

private data class Coverage(val root: WorkId, val outcome: Proposition, val covered: Set<WorkId>)

private fun Snapshot.coverage(): List<Coverage> {
    val parts = parts()
    val chosen = all<Decides>().filter { it.second.stance == Stance.ADOPT }.mapTo(LinkedHashSet()) { it.second.choice }
    return chosen.mapNotNull { root ->
        val outcome = get(root) as? Proposition ?: return@mapNotNull null
        if (!adopted(root)) return@mapNotNull null
        Coverage(root, outcome, closure(root) { parts[it].orEmpty() })
    }
}

fun Snapshot.outcomes(): List<OutcomeStatus> = coverage().map { (root, outcome, covered) ->
    val states = covered.asSequence().flatMap { proposition ->
        incident(proposition).asSequence().mapNotNull { id ->
            (get(id) as? Commits)?.takeIf { it.terms.consequent == proposition }?.state
        }
    }.groupingBy { it }.eachCount()
    OutcomeStatus(root, outcome.statement, outcome.weight, states)
}

fun Snapshot.obligations(): List<Obligation> = all<Commits>().filter { it.second.state in LIVE }.map { (id, c) ->
    Obligation(id, c.debtor, c.creditor, c.terms.consequent, c.terms.temporal, c.terms.deadline, c.state, c.inReview, c.atRisk)
}.toList()

fun Snapshot.changes(): List<Transition> =
    transitions().filter { it.verb in setOf("amend", "release", "cancel", "decide", "violate", "miss", "escalate") }.toList()

internal fun Snapshot.blockedBy(c: WorkId): Set<WorkId> =
    guardsOf(c.predicate).filterTo(HashSet()) { (get(it) as? Commits)?.state == State.CONDITIONAL && c.predicate in observedBy(it) }

private fun Snapshot.expiredBlockers(): Map<WorkId, WorkId> = buildMap {
    for ((id, work) in all<Commits>()) {
        val blocker = work.blockedAtExpiry ?: continue
        if (work.state == State.VIOLATED && (this@expiredBlockers[blocker] as? Commits)?.state == State.VIOLATED) {
            put(id, blocker)
        }
    }
}

private fun Snapshot.rootBlocker(
    id: WorkId,
    blocked: Map<WorkId, WorkId>,
    roots: MutableMap<WorkId, WorkId>,
): WorkId {
    roots[id]?.let { return it }
    var current = id
    val seen = LinkedHashSet<WorkId>()
    while (current !in roots) {
        if (!seen.add(current)) return current
        val next = blocked[current] ?: conditionalBlocker(current) ?: break
        current = next
    }
    val root = roots[current] ?: current
    for (item in seen) roots[item] = root
    return root
}

private fun Snapshot.conditionalBlocker(id: WorkId): WorkId? {
    if ((get(id) as? Commits)?.state != State.CONDITIONAL) return null
    return observedBy(id).firstOrNull {
        val work = get(it.id) as? Commits
        work != null && work.state != State.DISCHARGED
    }?.id
}

private fun Snapshot.coveringOutcomes(): Map<WorkId, List<Coverage>> {
    val index = HashMap<WorkId, MutableList<Coverage>>()
    for (outcome in coverage()) {
        for (part in outcome.covered) index.getOrPut(part) { ArrayList() }.add(outcome)
    }
    return index
}

private fun Snapshot.alerts(now: Long) =
    all<Commits>().mapNotNull { (id, c) ->
        val reviewEnds = c.reviewEnds
        when {
            c.state == State.PROPOSED && !c.consented -> Triple(id, c.creditor, "awaits consent") to c.terms.deadline
            c.inReview -> {
                val reviewer = c.terms.arbiter.takeIf { now > reviewEnds } ?: c.creditor
                Triple(id, reviewer, "awaits acceptance") to reviewEnds
            }
            c.escalation != null -> Triple(id, c.escalation.to.first(), c.escalation.witness) to c.terms.deadline
            c.state == State.VIOLATED -> Triple(id, c.creditor, "violated") to now
            c.state == State.CONDITIONAL && now > c.terms.deadline ->
                Triple(id, c.creditor, "overdue while blocked") to c.terms.deadline
            c.atRisk -> Triple(id, c.debtor ?: c.creditor, "at risk") to c.terms.deadline
            else -> null
        }
    }.toList()

fun Snapshot.attention(now: Long, minimumSlack: Long = 1): List<Attention> {
    val alerts = alerts(now)
    if (alerts.isEmpty()) return emptyList()
    val outcomes = coveringOutcomes()
    val effective = alerts.associate { (alert, due) -> alert.first to due }
    val blocked = expiredBlockers()
    val dependentsByBlocker = blocked.entries.groupBy({ it.value }, { it.key })
    val roots = HashMap<WorkId, WorkId>()
    return alerts.groupBy { rootBlocker(it.first.first, blocked, roots) }.map { (root, group) ->
        val (_, decider, why) = group.firstOrNull { it.first.first == root }?.first ?: group.first().first
        val dependents = closure(root) { parent ->
            blockedBy(parent) + dependentsByBlocker[parent].orEmpty()
        } - root
        val consequent = (get(root) as Commits).terms.consequent
        val weight = outcomes[consequent].orEmpty().sumOf { outcome ->
            val affected = dependents.count { (get(it) as? Commits)?.terms?.consequent in outcome.covered }
            outcome.outcome.weight * (1 + affected)
        }
        val rank = costOfDelay(weight, dependents.size, effective[root] ?: now, now, minimumSlack)
        Attention(root, decider, why, rank, dependents)
    }.sortedByDescending { it.rank }
}

fun costOfDelay(weight: Double, dependents: Int, due: Long, now: Long, minimumSlack: Long = 1): Double =
    weight.coerceAtLeast(1.0 + dependents) / maxOf(if (due == NEVER) NEVER else due - now, minimumSlack)

fun Snapshot.percentPlanComplete(from: Long, to: Long, group: (Commits) -> String = { it.debtor.toString() }): Map<String, Double> =
    all<Commits>().map { it.second }
        .filter { it.scored && it.terms.deadline in from until to }
        .groupBy(group)
        .mapValues { (_, due) -> due.count { it.state == State.DISCHARGED && (it.closedAt ?: NEVER) <= it.terms.deadline }.toDouble() / due.size }

fun Snapshot.capability(actor: WorkId, trustRoots: Set<WorkId>, depth: Int = 2): Double {
    val trusted = HashSet(trustRoots)
    var frontier: Set<WorkId> = trustRoots
    repeat(depth) {
        val next = HashSet<WorkId>()
        for (grantor in frontier) {
            if (grantor == actor) continue
            for (id in incident(grantor)) {
                val grant = get(id) as? Grants ?: continue
                if (grant.grantor == grantor && !grant.revoked && trusted.add(grant.grantee)) next.add(grant.grantee)
            }
        }
        frontier = next
    }
    val judged = incident(actor).mapNotNull { get(it) as? Commits }.filter {
        it.debtor == actor && it.creditor != actor && it.creditor in trusted &&
            (it.state == State.DISCHARGED || it.state == State.VIOLATED || it.lateCancellation)
    }
    return (judged.count { it.state == State.DISCHARGED } + 1.0) / (judged.size + 2.0)
}

fun Snapshot.couplings(): List<Coupling> {
    val found = LinkedHashSet<Coupling>()
    for ((a, x) in all<Commits>().filter { it.second.state in LIVE }) {
        for (leased in x.terms.lease) for (b in guardsOf(leased.predicate)) {
            if (b == a || leased.predicate !in observedBy(b)) continue
            val y = get(b) as? Commits ?: continue
            when {
                y.terms.lease.any { it.predicate in observedBy(a) } -> found += if (a.slot < b.slot) Coupling.CoDesign(a, b) else Coupling.CoDesign(b, a)
                b.predicate !in observedBy(a) -> found += Coupling.Dependency(a, b)
            }
        }
    }
    return found.toList()
}

fun Snapshot.stale(proposition: WorkId): Boolean = incident(proposition).any { id ->
    val attestation = get(id) as? Attests ?: return@any false
    attestation.proposition == proposition && attestation.verdict == Truth.HOLDS &&
        attestation.about.any { lastWrite(it.predicate) > attestation.atRevision }
}
