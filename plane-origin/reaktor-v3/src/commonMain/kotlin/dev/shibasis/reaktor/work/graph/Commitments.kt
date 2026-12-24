@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.commercial.CommercialPolicy
import dev.shibasis.reaktor.work.graph.commercial.DefectReference
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class Temporal { ACHIEVE, MAINTAIN }

enum class State { PROPOSED, CONDITIONAL, ACTIVE, DISCHARGED, VIOLATED, RELEASED, CANCELLED, DECLINED }

enum class Timeout { FAIL_CLOSED, OPTIMISTIC_AT_RISK }

enum class MergeLaw { EXCLUSIVE, COMMUTATIVE }

val LIVE = setOf(State.CONDITIONAL, State.ACTIVE)
val OPEN = setOf(State.PROPOSED, State.CONDITIONAL, State.ACTIVE)
val WITHDRAWN = setOf(State.DECLINED, State.CANCELLED, State.RELEASED)

/** Integral weights keep threshold decisions identical across platforms and journal replay. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.WeightedObligation")
data class WeightedObligation(val proposition: WorkId, val weight: Int)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Terms")
data class Terms(
    val debtor: WorkId?,
    val creditor: WorkId,
    val consequent: WorkId,
    val antecedent: WorkId? = null,
    val acceptance: WorkId? = null,
    val lease: Set<WorkId> = emptySet(),
    val temporal: Temporal = Temporal.ACHIEVE,
    val deadline: Long = NEVER,
    val heartbeat: Long = NEVER,
    val review: Long = DAY,
    val creditorDecides: Boolean = false,
    val deemedAccepted: Boolean = false,
    val timeout: Timeout = Timeout.FAIL_CLOSED,
    val merge: MergeLaw = MergeLaw.EXCLUSIVE,
    val arbiter: WorkId? = null,
    val category: String = "",
    val estimatedMillis: Long? = null,
    val minIndependence: Independence? = null,
    val standingAward: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val verificationPool: Set<WorkId> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val evidenceKind: EvidenceKind? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val maxEvidenceAge: Long = NEVER,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val obligations: List<WeightedObligation> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val acceptanceThreshold: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val followUp: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val curePeriod: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val cadence: Long = NEVER,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val linkedWork: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val paymentWindow: Long = 0L,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commercialPolicy: CommercialPolicy? = null,
) {
    /** A persisted zero from older terms selects the standard review window. */
    val reviewWindow: Long get() = if (review == 0L) DAY else review

    val acceptanceQuery: WorkId get() = acceptance ?: consequent

    internal val requiresProof: Boolean
        get() = minIndependence != null || verificationPool.isNotEmpty() || evidenceKind != null || maxEvidenceAge != NEVER

    val mayDeemWithoutProof: Boolean
        get() = deemedAccepted && !requiresProof && obligations.isEmpty() && followUp == null

    /** Weighted criteria supplement the original acceptance predicate and any independent proof. */
    val acceptanceExpr: QueryExpr
        get() {
            if (obligations.isEmpty()) return primary
            val weights = obligations.map { it.weight }
            val quorum = QueryExpr.Quorum(
                acceptanceThreshold ?: weights.sum(), obligations.map { QueryExpr.Holds(it.proposition) }, weights,
            )
            return QueryExpr.All(listOf(primary, quorum))
        }

    private val primary: QueryExpr
        get() = QueryExpr.Holds(acceptanceQuery).let { holds ->
            if (!requiresProof) {
                holds
            } else {
                val proof = QueryExpr.Attested(
                    consequent, minIndependence ?: Independence.INDEPENDENT,
                    verificationPool = verificationPool.ifEmpty { setOf(creditor) },
                    kind = evidenceKind, maxAge = maxEvidenceAge,
                )
                QueryExpr.All(listOf(holds, proof))
            }
        }

    fun conditions(): List<Pair<WorkId, QueryExpr>> =
        listOfNotNull(
            acceptanceQuery to acceptanceExpr,
            antecedent?.let { it to QueryExpr.Holds(it) },
            followUp?.let { it to QueryExpr.Holds(it) },
        )
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Escalation")
data class Escalation(val to: Set<WorkId>, val witness: String, val at: Long)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Amendment")
data class Amendment(val terms: Terms, val consents: Set<WorkId>)

@Serializable
@SerialName("commits")
data class Commits(
    val terms: Terms,
    val authority: WorkId,
    val proposer: WorkId,
    override val scope: WorkId,
    val state: State = State.PROPOSED,
    val consented: Boolean = proposer == terms.creditor,
    val atRisk: Boolean = false,
    val inReview: Boolean = false,
    val reviewSince: Long? = null,
    val parent: WorkId? = null,
    val respondsTo: WorkId? = null,
    val delegates: Set<WorkId> = emptySet(),
    val escalation: Escalation? = null,
    val pending: Amendment? = null,
    val closedAt: Long? = null,
    val reason: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val blockedAtExpiry: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val acceptedAt: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val cureSince: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val nextCheck: Long = NEVER,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val activatedAt: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deliveryRevision: Long = 0L,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val lastRejectedRevision: Long = 0L,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val revisionCount: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val lastDeliveryAt: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val disputeSince: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val lastDefects: List<DefectReference> = emptyList(),
) : Element {
    val debtor: WorkId? get() = terms.debtor
    val creditor: WorkId get() = terms.creditor
    val holdsLease: Boolean get() = state == State.ACTIVE && parent == null

    val cureEnds: Long get() = (cureSince ?: NEVER).plusTime(terms.curePeriod)
    val disputeEnds: Long get() = terms.commercialPolicy?.let {
        (disputeSince ?: NEVER).plusTime(it.disputeDurationMs)
    } ?: NEVER
    val dueAt: Long get() = when {
        acceptedAt != null && terms.curePeriod > 0 -> acceptedAt.plusTime(terms.curePeriod)
        state == State.ACTIVE && activatedAt != null && terms.paymentWindow > 0L ->
            activatedAt.plusTime(terms.paymentWindow)
        else -> terms.deadline
    }

    internal fun activate(now: Long) = copy(
        state = State.ACTIVE,
        activatedAt = if (terms.paymentWindow > 0L) now else activatedAt,
        nextCheck = now.plusTime(terms.cadence),
    )

    fun close(state: State, now: Long, reason: String? = null) = copy(
        state = state, closedAt = now, atRisk = false, inReview = false, reviewSince = null,
        reason = reason, nextCheck = NEVER, cureSince = null, disputeSince = null,
    )

    fun escalate(witness: String, now: Long, to: Set<WorkId>) = copy(escalation = Escalation(to, witness, now))

    val reviewEnds: Long get() = (reviewSince ?: NEVER).plusTime(terms.reviewWindow)

    fun resumeAfterReview(now: Long): Commits {
        val paused = (now - (reviewSince ?: now)).coerceAtLeast(0)
        val deadline = terms.deadline.plusTime(paused)
        return copy(
            terms = terms.copy(deadline = deadline), inReview = false, reviewSince = null,
            escalation = escalation?.takeUnless { it.witness == "review window lapsed" },
        )
    }
}

internal fun Long.plusTime(span: Long): Long =
    if (span < 0 || this >= NEVER - span) NEVER else this + span

internal fun Commits.expired(now: Long): Boolean =
    state in OPEN && !inReview && disputeSince == null && dueAt != NEVER && now > dueAt

/**
 * Protects a conditional payment commitment from premature deadline violation while its linked
 * work commitment holds a timely qualifying delivery in review, revision, or dispute.
 */
internal fun View.paymentClockProtected(commitment: Commits): Boolean {
    if (commitment.state != State.CONDITIONAL) return false
    val workId = commitment.terms.linkedWork ?: return false
    val work = read(workId) as? Commits ?: return false
    if (work.state != State.ACTIVE) return false
    return work.inReview ||
        work.disputeSince != null ||
        work.escalation?.witness == "review window lapsed" ||
        (commitment.terms.paymentWindow > 0L && !work.expired(now))
}

internal fun View.commitmentExpired(commitment: Commits, now: Long): Boolean =
    commitment.expired(now) && !paymentClockProtected(commitment)

internal val Commits.lateCancellation: Boolean
    get() = state == State.CANCELLED && closedAt != null && closedAt > terms.deadline

internal val Commits.scored: Boolean
    get() = terms.temporal == Temporal.ACHIEVE && state !in setOf(State.PROPOSED, State.DECLINED) &&
        (state != State.CANCELLED || lateCancellation)

internal fun View.validateTerms(id: WorkId, terms: Terms, updates: Map<WorkId, Element>) {
    if (terms.review < 0 || terms.heartbeat <= 0 || terms.maxEvidenceAge < 0 || terms.paymentWindow < 0) {
        refuse(id, "invalid review, heartbeat, payment or evidence interval")
    }
    terms.commercialPolicy?.let { policy ->
        if (policy.termsDigest.isBlank() || policy.maximumRevisions < 0 || policy.disputeDurationMs <= 0L) {
            refuse(id, "invalid commercial policy parameters")
        }
    }
    validateConditions(id, terms, updates)
    if (terms.verificationPool.isNotEmpty()) {
        for (verifier in terms.verificationPool) {
            if ((updates[verifier] ?: read(verifier)) !is Actor) refuse(verifier, "unknown verifier")
        }
        val goal = (updates[terms.consequent] ?: read(terms.consequent)) as? Proposition
        val selected = goal?.verifiers.orEmpty()
        if (selected.isNotEmpty() && !selected.containsAll(terms.verificationPool)) {
            refuse(id, "the verification pool conflicts with the proposition")
        }
    }
}

private fun View.validateConditions(id: WorkId, terms: Terms, updates: Map<WorkId, Element>) {
    val standing = terms.temporal == Temporal.MAINTAIN
    if (terms.curePeriod < 0 || terms.cadence <= 0 || !standing && terms.cadence != NEVER) {
        refuse(id, "invalid cure period or standing cadence")
    }
    if (standing && terms.followUp != null || !standing && terms.curePeriod > 0 && terms.followUp == null) {
        refuse(id, "a follow-up belongs to an achievement, a cure needs a follow-up or invariant")
    }
    val obligations = terms.obligations
    val total = obligations.sumOf { it.weight.toLong() }
    val threshold = terms.acceptanceThreshold
    if (obligations.any { it.weight <= 0 } || obligations.distinctBy { it.proposition }.size != obligations.size ||
        threshold != null && threshold.toLong() !in 1..total || threshold == null && total > Int.MAX_VALUE
    ) refuse(id, "invalid obligation weights or threshold")
    for (target in obligations.map { it.proposition } + listOfNotNull(terms.followUp)) {
        if ((updates[target] ?: read(target)) !is Proposition) refuse(target, "expected an obligation predicate")
    }
}

/** A conditional acceptance is durable in the deciding write. The lease and escrow stay live until completion. */
internal fun View.accept(work: Commits, reason: String? = null): Commits {
    if (work.terms.followUp?.let(::holds) != false) return work.close(State.DISCHARGED, now, reason)
    val resumed = if (work.inReview) work.resumeAfterReview(now) else work
    return resumed.copy(acceptedAt = now, reason = reason)
}
