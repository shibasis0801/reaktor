package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.hash.contentDigest

val Proposition.evidencePolicy: EvidencePolicy? get() = (query as? QueryExpr.Attested)?.policy

internal fun QueryExpr.usesEvidence(): Boolean = when (this) {
    is QueryExpr.Attested -> true
    is QueryExpr.Not -> expr.usesEvidence()
    is QueryExpr.All -> items.any { it.usesEvidence() }
    is QueryExpr.AnyOf -> items.any { it.usesEvidence() }
    is QueryExpr.Quorum -> items.any { it.usesEvidence() }
    else -> false
}

fun verifiedProposition(
    statement: String,
    scope: WorkId,
    id: WorkId,
    policy: EvidencePolicy,
    minimum: Independence = Independence.INDEPENDENT,
): Proposition = Proposition(
    statement, scope, query = QueryExpr.Attested(id, minimum, requireFresh = true, policy = policy),
    verifiers = setOf(policy.verifier),
)

internal fun View.provenance(
    target: Proposition,
    grant: WorkId,
    about: Set<WorkId>,
    level: Independence,
): EvidenceProvenance? {
    val policy = target.evidencePolicy ?: return null
    val subject = get<Subject>(policy.subject)
    if (policy.subject !in about || subject.scope != target.scope) refuse(policy.subject, "wrong evidence subject")
    if (now >= policy.expiresAt) refuse(policy.subject, "the evidence window has closed")
    if (level < (target.query as QueryExpr.Attested).minIndependence) {
        refuse(policy.verifier, "the verifier is not sufficiently independent")
    }
    return EvidenceProvenance(policy, grant, snapshot.lastWrite(policy.subject.predicate), factors(policy.verifier))
}

internal fun Record.current(now: Long, maximum: Long): Boolean =
    at <= now && (maximum == NEVER || now <= at.plusTime(maximum))

/** A caller can add dependencies but cannot omit the goal, its rule inputs or the leased work. */
internal fun View.coverage(proposition: WorkId, supplied: Set<WorkId>): Set<WorkId> {
    val covered = supplied.toMutableSet()
    val pending = ArrayDeque(listOf(proposition))
    val seen = HashSet<WorkId>()
    for ((_, producer) in producers(proposition)) {
        covered += producer.terms.lease
        pending.addLast(producer.terms.acceptanceQuery)
    }
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!seen.add(id)) continue
        val goal = read(id) as? Proposition ?: continue
        covered += id
        goal.query.collectInputs(covered, pending)
    }
    return covered
}

private fun QueryExpr.collectInputs(covered: MutableSet<WorkId>, pending: ArrayDeque<WorkId>) {
    when (this) {
        is QueryExpr.Rule -> covered.addAll(subjects)
        is QueryExpr.Holds -> pending.addLast(proposition)
        is QueryExpr.Attested -> {
            policy?.let { covered.add(it.subject) }
            pending.addLast(proposition)
        }
        is QueryExpr.Not -> expr.collectInputs(covered, pending)
        is QueryExpr.All -> items.forEach { it.collectInputs(covered, pending) }
        is QueryExpr.AnyOf -> items.forEach { it.collectInputs(covered, pending) }
        is QueryExpr.Quorum -> items.forEach { it.collectInputs(covered, pending) }
        is QueryExpr.Decided -> covered.add(choice)
        is QueryExpr.CommitmentState -> covered.add(commitment)
        is QueryExpr.SettlementVerified -> covered.add(subject)
        is QueryExpr.Const -> Unit
    }
}

internal fun View.bindInputs(proposition: WorkId, supplied: Set<WorkId>): Set<WorkId> =
    coverage(proposition, supplied).also { ids ->
        for (id in ids) if (read(id) == null) refuse(id, "unknown evidence input")
    }

@OptIn(InternalV3Api::class)
internal fun View.qualifies(target: Proposition, proof: Attests): Boolean {
    if (proof.scope != target.scope || proof.atRevision !in 0..snapshot.sequence) return false
    if (read(proof.verifier) !is Actor || !proof.about.containsAll(coverage(proof.proposition, emptySet()))) return false
    val source = proof.authority ?: return false
    val authority = read(source) as? Grants ?: return false
    if (!eligibleToAttest(proof.proposition, target, source, authority, proof.verifier) || !grantLive(source)) return false
    val record = read(proof.evidence) as? Record ?: return false
    val policy = target.evidencePolicy
    if (record.source != proof.verifier || record.scope != target.scope) return false
    if (record.digest != contentDigest(record.content)) return false
    if (!record.current(now, policy?.maxAge ?: NEVER)) return false
    if (policy == null) return proof.provenance == null && proof.kind != EvidenceKind.MEASUREMENT
    val origin = proof.provenance ?: return false
    if (origin.policy != policy || now >= policy.expiresAt || proof.kind != policy.kind) return false
    if (origin.authority != source || origin.factors != factors(proof.verifier)) return false
    if (proof.kind == EvidenceKind.MEASUREMENT) {
        val reading = proof.measurement ?: return false
        if (reading.evaluate(policy) != proof.verdict || reading.payload() != record.content) return false
    }
    val subject = read(policy.subject) as? Subject ?: return false
    return subject.scope == target.scope && policy.subject in proof.about &&
        origin.subjectRevision == snapshot.lastWrite(policy.subject.predicate) &&
        origin.subjectRevision <= proof.atRevision
}

fun View.factors(actor: WorkId): Set<String> =
    (read(actor) as? Actor)?.factors.orEmpty() + principals(actor).map { "principal $it" }

fun View.grantors(actor: WorkId): Set<WorkId> = incident(actor).mapNotNullTo(LinkedHashSet()) { id ->
    if ((snapshot[id] as? Grants)?.grantee != actor) return@mapNotNullTo null
    (read(id) as? Grants)?.takeIf { it.grantee == actor && grantLive(id) }?.grantor
}

fun View.lineage(actor: WorkId): Set<WorkId> =
    closure(actor) { if (it == Store.ENGINE) emptyList() else grantors(it) } - actor

fun Snapshot.creator(element: WorkId): WorkId? = createdBy(element)

private fun QueryExpr.reportBindings(target: WorkId): List<ReportBinding> = when (this) {
    is QueryExpr.Attested -> if (proposition == target) listOfNotNull(report) else emptyList()
    is QueryExpr.All -> items.flatMap { it.reportBindings(target) }
    is QueryExpr.AnyOf -> items.flatMap { it.reportBindings(target) }
    is QueryExpr.Quorum -> items.flatMap { it.reportBindings(target) }
    is QueryExpr.Not -> expr.reportBindings(target)
    else -> emptyList()
}

fun View.producers(proposition: WorkId): List<Pair<WorkId, Commits>> {
    val found = LinkedHashMap<WorkId, Commits>()
    val pending = ArrayDeque<Pair<WorkId, Commits>>()
    fun include(id: WorkId) {
        (read(id) as? Commits)?.let { pending.addLast(id to it) }
    }
    fun producing(goal: WorkId) {
        for (id in incident(goal)) {
            val terms = (snapshot[id] as? Commits)?.terms ?: continue
            if (terms.consequent == goal || terms.acceptance == goal || terms.followUp == goal ||
                terms.obligations.any { it.proposition == goal }
            ) include(id)
        }
    }
    producing(proposition)
    // A separate receipt or signal still has the producer of its step. Reading it directly must
    // not make the step's own report look like an independent measurement.
    for (ref in snapshot.referencesTo(proposition)) {
        if (snapshot[ref] !is Proposition) continue
        for (binding in get<Proposition>(ref).query.reportBindings(proposition)) {
            binding.commitment?.let(::include) ?: producing(ref)
        }
    }
    while (pending.isNotEmpty()) {
        val (id, x) = pending.removeFirst()
        if (!x.consented || x.state == State.PROPOSED || x.state == State.DECLINED || id in found) continue
        found[id] = x
        for (child in x.delegates) (read(child) as? Commits)?.let { pending.addLast(child to it) }
    }
    return found.toList()
}

// V3 03-graph: self when the verifier produced the subject; related when they share a factor, the
// verifier's authority descends from a producer, or a producer made it; mechanical only for a checker
// that existed before the work and that no producer controls.
fun View.independence(verifier: WorkId, proposition: WorkId): Independence {
    val producers = producers(proposition)
    val debtors = producers.mapNotNullTo(LinkedHashSet()) { it.second.debtor }
    if (debtors.any { it == verifier || actsFor(verifier, it) }) return Independence.SELF
    val mine = factors(verifier)
    fun controllers(actor: WorkId) = (lineage(actor) + listOfNotNull(snapshot.creator(actor))) - Store.ENGINE
    val controlling = controllers(verifier)
    if (debtors.any { debtor ->
            val theirs = controllers(debtor)
            debtor in controlling || verifier in theirs || controlling.any { it in theirs } ||
                actsFor(debtor, verifier) || factors(debtor).any { it in mine }
        }
    ) {
        return Independence.RELATED
    }
    val since = snapshot.createdAt(verifier)
    val checker = (read(verifier) as? Actor)?.checker == true
    val predates = since != null && producers.all { (id, _) -> since < (snapshot.createdAt(id) ?: Long.MAX_VALUE) }
    return if (checker && predates) Independence.MECHANICAL else Independence.INDEPENDENT
}

fun Snapshot.standing(proposition: WorkId, at: Independence, now: Long, rules: Rules = Rules.NONE): Truth =
    View(this, now, rules = rules).evaluate(QueryExpr.Attested(proposition, at))
