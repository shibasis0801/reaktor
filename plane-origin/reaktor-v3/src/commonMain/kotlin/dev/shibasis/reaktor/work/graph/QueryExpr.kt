@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.commercial.SettlementReceiptRecord
import dev.shibasis.reaktor.work.graph.spine.AttestationCandidate
import dev.shibasis.reaktor.work.graph.spine.V3Spine
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.QueryExpr")
sealed interface QueryExpr {
    @Serializable
    @SerialName("const")
    data class Const(val truth: Truth) : QueryExpr

    @Serializable
    @SerialName("all")
    data class All(val items: List<QueryExpr>) : QueryExpr

    @Serializable
    @SerialName("any")
    data class AnyOf(val items: List<QueryExpr>) : QueryExpr

    @Serializable
    @SerialName("not")
    data class Not(val expr: QueryExpr) : QueryExpr

    @Serializable
    @SerialName("quorum")
    data class Quorum(
        val needed: Int,
        val items: List<QueryExpr>,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val weights: List<Int> = emptyList(),
    ) : QueryExpr {
        init {
            require(weights.isEmpty() || weights.size == items.size && weights.all { it > 0 })
        }
    }

    @Serializable
    @SerialName("holds")
    data class Holds(val proposition: WorkId) : QueryExpr

    @Serializable
    @SerialName("state")
    data class CommitmentState(val commitment: WorkId, val allowed: Set<State>) : QueryExpr

    @Serializable
    @SerialName("attested")
    data class Attested(
        val proposition: WorkId,
        val minIndependence: Independence = Independence.INDEPENDENT,
        val requireFresh: Boolean = true,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val policy: EvidencePolicy? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val report: ReportBinding? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val verificationPool: Set<WorkId> = emptySet(),
        @EncodeDefault(EncodeDefault.Mode.NEVER) val kind: EvidenceKind? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val maxAge: Long = NEVER,
    ) : QueryExpr {
        init {
            require(policy == null || requireFresh && minIndependence >= Independence.INDEPENDENT)
            require(report == null || requireFresh && policy == null && kind == null)
            require(maxAge >= 0 && (policy == null || kind == null || policy.kind == kind))
        }
    }

    @Serializable
    @SerialName("decided")
    data class Decided(val choice: WorkId, val stance: Stance = Stance.ADOPT) : QueryExpr

    @Serializable
    @SerialName("rule")
    data class Rule(val name: String, val subjects: List<WorkId> = emptyList(), val args: Map<String, String> = emptyMap()) : QueryExpr

    @Serializable
    @SerialName("settlement-verified")
    data class SettlementVerified(
        val subject: WorkId,
        val termsDigest: String,
        val currency: String,
        val expectedAmountMinor: Long,
    ) : QueryExpr
}

/** A workflow event from the debtor of the enclosing or named obligation, or an external observation. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.ReportBinding")
data class ReportBinding(val commitment: WorkId? = null, val external: Boolean = false)

fun truthOf(condition: Boolean) = if (condition) Truth.HOLDS else Truth.FAILS

fun interface SubjectRule {
    fun evaluate(view: View, subjects: List<WorkId>, args: Map<String, String>): Truth
}

class Rules(private val table: Map<String, SubjectRule> = emptyMap()) {
    operator fun get(name: String): SubjectRule? = table[name] ?: builtIn[name]

    fun with(name: String, rule: SubjectRule) = Rules(table + (name to rule))

    companion object {
        val NONE = Rules()

        private fun View.extent(id: WorkId) = get<Subject>(id).extent ?: JsonNull

        private fun View.number(id: WorkId) = (extent(id) as? JsonPrimitive)?.doubleOrNull

        private fun Map<String, String>.json() = Json.parseToJsonElement(this["value"] ?: "true")

        private fun Map<String, String>.number() = this["value"]?.toDoubleOrNull()

        private val builtIn: Map<String, SubjectRule> = mapOf(
            "equals" to SubjectRule { view, subjects, args ->
                truthOf(subjects.all { view.extent(it) == args.json() })
            },
            "field-equals" to SubjectRule { view, subjects, args ->
                val name = args["field"] ?: return@SubjectRule Truth.UNKNOWN
                val value = args.json()
                truthOf(subjects.all { (view.extent(it) as? JsonObject)?.get(name) == value })
            },
            "exists" to SubjectRule { view, subjects, _ -> truthOf(subjects.all { view.read(it) != null }) },
            "below" to SubjectRule { view, subjects, args ->
                val limit = args.number() ?: return@SubjectRule Truth.UNKNOWN
                truthOf(subjects.all { view.number(it)?.let { value -> value < limit } == true })
            },
            "at-least" to SubjectRule { view, subjects, args ->
                val limit = args.number() ?: return@SubjectRule Truth.UNKNOWN
                truthOf(subjects.all { view.number(it)?.let { value -> value >= limit } == true })
            },
        )
    }
}

class BudgetExceeded : RuntimeException("the query exceeded its synchronous budget")

class View(val snapshot: Snapshot, val now: Long, private val budget: Int = Int.MAX_VALUE, val rules: Rules = Rules.NONE) {
    val reads = PredicateSet()
    internal var nextEvidenceExpiry: Long = NEVER
        private set
    private var steps = 0
    private val evaluating = LinkedHashSet<WorkId>()

    private fun step() {
        if (++steps > budget) throw BudgetExceeded()
    }

    fun read(id: WorkId): Element? {
        step()
        reads.add(id.predicate)
        return snapshot[id]
    }

    fun incident(id: WorkId): List<WorkId> {
        step()
        reads.add(id.dependents)
        return snapshot.incident(id)
    }

    inline fun <reified T : Element> get(id: WorkId): T =
        read(id) as? T ?: refuse(id, "$id is not a ${T::class.simpleName}")

    fun truth(proposition: WorkId): Truth {
        val query = get<Proposition>(proposition).query
        if (!evaluating.add(proposition)) return Truth.UNKNOWN
        try {
            return evaluate(query)
        } finally {
            evaluating.remove(proposition)
        }
    }

    fun holds(proposition: WorkId): Boolean = truth(proposition) == Truth.HOLDS

    fun accepted(terms: Terms): Truth = evaluate(terms.acceptanceExpr)

    fun actsFor(actor: WorkId, principal: WorkId?): Boolean {
        if (principal == null) return false
        if (actor == principal) return true
        step()
        reads.add(principal.dependents)
        return snapshot.delegationsOf(principal).any { id ->
            val grant = read(id) as? Grants
            grant != null && grant.grantee == actor && Right.ACT_FOR in grant.rights && grantLive(id)
        }
    }

    fun principals(actor: WorkId): Set<WorkId> = incident(actor).mapNotNullTo(LinkedHashSet()) { id ->
        if ((snapshot[id] as? Grants)?.grantee != actor) return@mapNotNullTo null
        (read(id) as? Grants)?.takeIf { it.grantee == actor && Right.ACT_FOR in it.rights && grantLive(id) }?.grantor
    }

    fun evaluate(expr: QueryExpr): Truth = when (expr) {
        is QueryExpr.Const -> expr.truth

        is QueryExpr.All -> all(expr.items)

        is QueryExpr.AnyOf -> anyOf(expr.items)

        is QueryExpr.Not -> when (evaluate(expr.expr)) {
            Truth.HOLDS -> Truth.FAILS
            Truth.FAILS -> Truth.HOLDS
            Truth.UNKNOWN -> Truth.UNKNOWN
        }

        is QueryExpr.Quorum -> quorum(expr)

        is QueryExpr.Holds -> truth(expr.proposition)

        is QueryExpr.CommitmentState -> truthOf(get<Commits>(expr.commitment).state in expr.allowed)

        is QueryExpr.Attested -> attested(expr)

        is QueryExpr.Decided -> decided(expr)

        is QueryExpr.Rule -> (rules[expr.name] ?: refuse(null, "no rule is named ${expr.name}")).evaluate(this, expr.subjects, expr.args)

        is QueryExpr.SettlementVerified -> settlementVerified(expr)
    }

    private fun settlementVerified(expr: QueryExpr.SettlementVerified): Truth {
        val subject = read(expr.subject) as? Subject ?: return Truth.UNKNOWN
        val extent = subject.extent as? JsonObject ?: return Truth.UNKNOWN
        val state = (extent["state"] as? JsonPrimitive)?.content ?: return Truth.UNKNOWN
        val funded = (extent["funded"] as? JsonPrimitive)?.booleanOrNull ?: false
        val reversed = (extent["reversed"] as? JsonPrimitive)?.booleanOrNull ?: false
        val termsDigest = (extent["termsDigest"] as? JsonPrimitive)?.content
        val currency = (extent["currency"] as? JsonPrimitive)?.content
        val amountMinor = (extent["amountMinor"] as? JsonPrimitive)?.longOrNull
        val providerEventId = (extent["providerEventId"] as? JsonPrimitive)?.content.orEmpty()
        return when {
            reversed || state == SettlementReceiptRecord.REVERSED || state == SettlementReceiptRecord.FAILED -> Truth.FAILS
            !funded || termsDigest != expr.termsDigest || currency != expr.currency ||
                amountMinor != expr.expectedAmountMinor -> Truth.FAILS
            providerEventId.isBlank() -> Truth.UNKNOWN
            state == SettlementReceiptRecord.CONFIRMED || state == SettlementReceiptRecord.RECONCILED -> Truth.HOLDS
            else -> Truth.UNKNOWN
        }
    }

    private fun all(items: List<QueryExpr>): Truth {
        var unknown = false
        for (item in items) {
            when (evaluate(item)) {
                Truth.FAILS -> return Truth.FAILS
                Truth.UNKNOWN -> unknown = true
                Truth.HOLDS -> Unit
            }
        }
        return if (unknown) Truth.UNKNOWN else Truth.HOLDS
    }

    private fun anyOf(items: List<QueryExpr>): Truth {
        var unknown = false
        for (item in items) {
            when (evaluate(item)) {
                Truth.HOLDS -> return Truth.HOLDS
                Truth.UNKNOWN -> unknown = true
                Truth.FAILS -> Unit
            }
        }
        return if (unknown) Truth.UNKNOWN else Truth.FAILS
    }

    private fun quorum(query: QueryExpr.Quorum): Truth {
        var holding = 0L
        var possible = if (query.weights.isEmpty()) query.items.size.toLong() else query.weights.sumOf { it.toLong() }
        for ((index, item) in query.items.withIndex()) {
            val weight = query.weights.getOrNull(index) ?: 1
            when (evaluate(item)) {
                Truth.HOLDS -> holding += weight
                Truth.FAILS -> possible -= weight
                Truth.UNKNOWN -> Unit
            }
            if (holding >= query.needed) return Truth.HOLDS
            if (possible < query.needed) return Truth.FAILS
        }
        return when {
            holding >= query.needed -> Truth.HOLDS
            possible >= query.needed -> Truth.UNKNOWN
            else -> Truth.FAILS
        }
    }

    // Attestations and decisions are never rewritten (Store refuses it), so their family, level and
    // verdict are read without entering the read set; the dependents predicate covers new ones.
    private fun attested(expr: QueryExpr.Attested): Truth {
        val proposition = read(expr.proposition) as? Proposition ?: return Truth.UNKNOWN
        val policy = proposition.evidencePolicy
        if (expr.report != null && policy == null) return reported(expr, proposition, expr.report)
        if (expr.policy != null && expr.policy != policy) return Truth.UNKNOWN
        if (policy != null && expr.policy == null && expr.kind == null && policy.kind != EvidenceKind.MEASUREMENT) {
            return Truth.UNKNOWN
        }
        val candidates = incident(expr.proposition).mapNotNull { id ->
            val proof = snapshot[id] as? Attests ?: return@mapNotNull null
            if (proof.proposition != expr.proposition || withdrawn(id)) return@mapNotNull null
            if (!eligibleProof(expr, proposition, proof)) return@mapNotNull null
            AttestationCandidate(
                id.slot, proof.independence, independence(proof.verifier, expr.proposition), proof.verdict,
                stale = stale(proof), atRevision = proof.atRevision,
            )
        }
        val minimum = if (policy == null) expr.minIndependence else maxOf(
            expr.minIndependence, (proposition.query as QueryExpr.Attested).minIndependence,
        )
        val result = V3Spine.select().rankAttestations(candidates, minimum, true)
        if (result.found) return result.verdict
        return Truth.UNKNOWN
    }

    private fun eligibleProof(expr: QueryExpr.Attested, target: Proposition, proof: Attests): Boolean {
        if (expr.verificationPool.isNotEmpty() && proof.verifier !in expr.verificationPool) return false
        val policy = target.evidencePolicy
        if (expr.kind != null && expr.kind != proof.kind) return false
        if (expr.report == null && policy == null && expr.kind == null && proof.kind == EvidenceKind.RECEIPT &&
            expr.minIndependence >= Independence.INDEPENDENT
        ) return false
        if (!qualifies(target, proof)) return false
        val record = read(proof.evidence) as? Record ?: return false
        val maximum = minOf(expr.maxAge, policy?.maxAge ?: NEVER)
        if (!record.current(now, maximum)) return false
        val boundary = minOf(record.at.plusTime(maximum).plusTime(1), policy?.expiresAt ?: NEVER)
        var source = proof.authority
        nextEvidenceExpiry = minOf(nextEvidenceExpiry, boundary)
        while (source != null) {
            val grant = read(source) as? Grants ?: return false
            nextEvidenceExpiry = minOf(nextEvidenceExpiry, grant.expiry)
            source = grant.parent
        }
        return true
    }

    // A debtor can acknowledge execution. This query never changes the strength of its evidence.
    private fun reported(expr: QueryExpr.Attested, target: Proposition, binding: ReportBinding): Truth {
        val obligation = binding.commitment ?: run {
            val goal = evaluating.lastOrNull() ?: expr.proposition
            incident(goal).singleOrNull { (snapshot[it] as? Commits)?.terms?.consequent == goal }
        } ?: return Truth.UNKNOWN
        val work = read(obligation) as? Commits ?: return Truth.UNKNOWN
        if (work.scope != target.scope || work.debtor == null) return Truth.UNKNOWN
        val latest = incident(expr.proposition).mapNotNull { id ->
            val proof = snapshot[id] as? Attests ?: return@mapNotNull null
            if (proof.proposition != expr.proposition || proof.scope != work.scope) return@mapNotNull null
            if (withdrawn(id)) return@mapNotNull null
            if (proof.atRevision < (snapshot.createdAt(obligation) ?: 0L) || stale(proof)) return@mapNotNull null
            val record = read(proof.evidence) as? Record ?: return@mapNotNull null
            if (record.source != proof.verifier || record.at > now || record.scope != work.scope) return@mapNotNull null
            if (!eligibleProof(expr, target, proof)) return@mapNotNull null
            if (binding.external) {
                val level = independence(proof.verifier, work.terms.consequent)
                if (minOf(level, proof.independence) < expr.minIndependence) return@mapNotNull null
            } else if (proof.verifier != work.debtor) return@mapNotNull null
            id to proof
        }.maxWithOrNull(compareBy({ it.second.atRevision }, { it.first.slot }))
        return latest?.second?.verdict ?: Truth.UNKNOWN
    }

    /** Validate the cited attestation itself, even when another one also satisfies the proposition. */
    fun currentAttestation(id: WorkId): Attests? {
        val proof = read(id) as? Attests ?: return null
        val target = read(proof.proposition) as? Proposition ?: return null
        if (withdrawn(id) || stale(proof) || !qualifies(target, proof)) return null
        val record = read(proof.evidence) as? Record ?: return null
        if (record.source != proof.verifier || record.scope != proof.scope || record.at > now) return null
        if (target.evidencePolicy != null) {
            val level = minOf(proof.independence, independence(proof.verifier, proof.proposition))
            if (level < (target.query as QueryExpr.Attested).minIndependence) return null
        }
        return proof
    }

    fun withdrawn(id: WorkId): Boolean = incident(id).any { edge ->
        (snapshot[edge] as? Withdraws)?.attestation == id
    }

    private fun stale(attestation: Attests): Boolean =
        attestation.about.any { about ->
            read(about) == null || snapshot.lastWrite(about.predicate) > attestation.atRevision
        }

    private fun decided(expr: QueryExpr.Decided): Truth {
        val decisions = incident(expr.choice).mapNotNull { id ->
            (snapshot[id] as? Decides)?.takeIf {
                it.choice ==
                    expr.choice
            }?.let { id to it }
        }
        val superseded = decisions.mapNotNullTo(HashSet()) { it.second.supersedes }
        val standing = decisions.filter { it.first !in superseded }.map { it.second }
        val held = if (expr.stance == Stance.ADOPT) {
            adoption(standing) { (read(it.authority) as? Grants)?.rule ?: DecisionRule.Authority }
        } else {
            standing.any { it.stance == expr.stance }
        }
        return truthOf(held)
    }
}

internal fun adoption(standing: List<Decides>, ruleOf: (Decides) -> DecisionRule): Boolean {
    val votes = standing.map { it to ruleOf(it) }
    if (votes.any { (decision, rule) ->
            decision.stance == Stance.VETO && rule is DecisionRule.Veto &&
                decision.decider in rule.holders
        }
    ) {
        return false
    }
    return votes.filter {
        it.first.stance == Stance.ADOPT
    }.groupBy({ it.second }, { it.first.decider }).any { (rule, deciders) ->
        rule !is DecisionRule.Quorum || deciders.filter { it in rule.members }.toSet().size >= rule.needed
    }
}

class Evaluated(val truth: Truth?, val reads: PredicateSet)

fun Snapshot.evaluate(expr: QueryExpr, now: Long, budget: Int = Int.MAX_VALUE, rules: Rules = Rules.NONE): Evaluated {
    val view = View(this, now, budget, rules)
    val truth = try {
        view.evaluate(expr)
    } catch (_: BudgetExceeded) {
        null
    }
    return Evaluated(truth, view.reads)
}

fun Snapshot.evaluate(proposition: WorkId, now: Long, budget: Int = Int.MAX_VALUE, rules: Rules = Rules.NONE): Evaluated =
    evaluate(QueryExpr.Holds(proposition), now, budget, rules)

fun refuse(predicate: WorkId?, reason: String): Nothing = throw Refusal(Witness(Clause.VALIDITY, predicate, reason = reason))
