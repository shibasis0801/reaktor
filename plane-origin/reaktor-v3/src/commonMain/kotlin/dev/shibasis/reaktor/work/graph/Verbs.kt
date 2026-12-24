@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.commercial.DefectReference
import dev.shibasis.reaktor.work.graph.commercial.QualifyingDelivery
import dev.shibasis.reaktor.work.graph.hash.contentDigest
import dev.shibasis.reaktor.work.graph.index.DueIndex
import dev.shibasis.reaktor.work.graph.lifecycle.Settlement
import dev.shibasis.reaktor.work.graph.lifecycle.reopenClaim
import dev.shibasis.reaktor.work.graph.proof.Measurement
import dev.shibasis.reaktor.work.graph.resources.Allocation
import dev.shibasis.reaktor.work.graph.resources.buildSettlement

fun interface WakeTimer {
    fun arm(at: Long?)
}

class WorkGraph private constructor(
    val store: Store,
    private val timer: WakeTimer?,
    trackLiveness: Boolean,
    initial: Schedule?,
) {
    constructor(
        store: Store = Store(),
        timer: WakeTimer? = null,
        trackLiveness: Boolean = true,
    ) : this(store, timer, trackLiveness, null)

    /** Only a quiescent writer may capture a schedule. Forks own independent roots of the persistent indexes. */
    @InternalV3Api
    class Schedule internal constructor(graph: WorkGraph) {
        val snapshot = graph.store.snapshot()
        private val rules = graph.store.rules
        internal val liveness: Liveness = Liveness().also { it.copyFrom(graph.liveness) }
        internal val due = DueIndex()
        internal val grantsDue = DueIndex()

        init {
            graph.reactor.capture(this)
        }

        internal fun matches(store: Store) = snapshot === store.snapshot() && rules === store.rules

        fun stage(store: Store): WorkGraph {
            require(matches(store)) { "A staged schedule belongs to one snapshot and rule set" }
            return WorkGraph(store, null, true, this)
        }

        fun nextDue(now: Long): Long? = listOfNotNull(due.first(), grantsDue.first()).minOrNull()?.coerceAtLeast(now)
    }

    @InternalV3Api
    fun schedule() = Schedule(this)

    val liveness: Liveness = Liveness().also {
        if (initial != null) it.copyFrom(initial.liveness) else if (trackLiveness) it.rebuild(store.snapshot())
    }
    val reactor: Reactor = Reactor(this, initial).also { if (trackLiveness) store.listen(it) }

    init {
        store.onRestore { snapshot, schedule ->
            if (schedule != null && schedule.matches(store)) {
                liveness.copyFrom(schedule.liveness)
                reactor.restore(schedule)
            } else {
                liveness.rebuild(snapshot)
                reactor.rebuild(snapshot)
            }
        }
        if (timer != null) {
            store.listen { _, commit -> timer.arm(nextDue(commit.at)) }
            timer.arm(nextDue(store.observedTime))
        }
    }

    fun party(actor: WorkId, grant: WorkId) = Party(this, actor, grant)

    val engine: Party get() = party(Store.ENGINE, Store.ENGINE_GRANT)

    fun nextDue(now: Long): Long? = reactor.nextDue(now)

    fun tick(now: Long) {
        reactor.tick(now)
        timer?.arm(nextDue(store.observedTime))
    }

    @InternalV3Api
    fun <T> savepoint(block: () -> T): T = store.savepoint(block)
}

class Party(val graph: WorkGraph, val actor: WorkId, val grant: WorkId) {
    private val store: Store get() = graph.store

    fun submit(now: Long, key: WorkId? = null, change: Change): Outcome = store.submit(Submission(actor, grant, now, change, key))

    private fun creating(now: Long, build: (WorkId, View) -> Patch): Pair<WorkId, Outcome> {
        val id = store.allocate()
        return id to submit(now, key = id) { view -> build(id, view) }
    }

    fun add(element: Element, now: Long) = creating(now) { id, _ -> Patch("add", mapOf(id to element)) }

    fun write(id: WorkId, now: Long, permissions: Set<WorkId> = emptySet(), edit: (Element) -> Element) = submit(now) { view ->
        Patch("write", mapOf(id to edit(view.read(id) ?: refuse(id, "$id does not exist"))), permissions = permissions)
    }

    fun merge(id: WorkId, now: Long, edit: (Element) -> Element) = submit(now) {
        Patch("merge", merges = mapOf(id to edit))
    }

    fun observe(id: WorkId, element: Element, now: Long) = submit(now) { buildObservation(it, id, element) }

    internal fun buildObservation(view: View, id: WorkId, element: Element): Patch {
        if (actor != Store.ENGINE ||
            grant != Store.ENGINE_GRANT
        ) {
            refuse(id, "only the engine admits external observations")
        }
        val previous = view.get<Subject>(id)
        if (element !is Subject ||
            previous.copy(extent = element.extent) != element
        ) {
            refuse(id, "an observation changes only subject extent")
        }
        return Patch("observe", mapOf(id to element), observation = true).asVerb()
    }

    fun grant(
        to: WorkId,
        rights: Set<Right>,
        over: WorkId,
        now: Long,
        condition: WorkId? = null,
        expiry: Long = NEVER,
        budget: Map<WorkId, Long> = emptyMap(),
        rule: DecisionRule = DecisionRule.Authority,
    ) = creating(now) { id, view -> buildGrant(view, id, to, rights, over, condition, expiry, budget, rule) }

    internal fun buildGrant(
        view: View,
        id: WorkId,
        to: WorkId,
        rights: Set<Right>,
        over: WorkId,
        condition: WorkId?,
        expiry: Long,
        budget: Map<WorkId, Long>,
        rule: DecisionRule,
    ): Patch {
        val budgets = budget.map { (resource, amount) -> Budget(resource, amount) }
        val child = Grants(actor, to, rights, over, condition, expiry, budgets, rule, parent = grant)
        return GrantIssuance(view, grant).patch(id, child)
    }

    @InternalV3Api
    fun authorizeReview(to: WorkId, choice: WorkId, now: Long) = creating(now) { id, view ->
        val review = view.get<Commits>(choice)
        if (actor != Store.ENGINE || grant != Store.ENGINE_GRANT ||
            !review.inReview
        ) {
            refuse(choice, "only the engine assigns authority for an open review")
        }
        val authority = Grants(actor, to, setOf(Right.DECIDE), review.scope, review = choice, parent = grant)
        Patch("grant", mapOf(id to authority)).asVerb()
    }

    fun retire(ids: Set<WorkId>, now: Long) = submit(now) { view -> buildRetire(view, ids) }

    internal fun buildRetire(view: View, ids: Set<WorkId>): Patch {
        if (actor != Store.ENGINE || grant != Store.ENGINE_GRANT) {
            throw Refusal(Witness(Clause.AUTHORITY, reason = "only the engine retires closed history"))
        }
        view.snapshot.requireRetirement(ids, view.now)
        return Patch("retire").removing(ids)
    }

    fun revoke(target: WorkId, now: Long) = submit(now) { view -> buildRevoke(view, target) }

    internal fun buildRevoke(view: View, target: WorkId): Patch {
        val granted = view.get<Grants>(target)
        if (!view.represents(actor, granted.grantor, granted.over)) refuse(target, "only the grantor revokes")
        return Patch("revoke", mapOf(target to granted.copy(revoked = true))).asVerb()
    }

    fun propose(terms: Terms, now: Long, respondsTo: WorkId? = null) = creating(now) { id, view ->
        buildPropose(view, id, terms, respondsTo)
    }

    internal fun buildPropose(view: View, id: WorkId, terms: Terms, respondsTo: WorkId?): Patch {
        val authority = view.get<Grants>(grant)
        if (terms.debtor == null && actor != terms.creditor) refuse(id, "only the creditor can post an open call")
        respondsTo?.let { call ->
            val open = view.get<Commits>(call)
            if (open.state != State.PROPOSED || open.debtor != null || open.expired(view.now)) {
                refuse(call, "$call is not an open call")
            }
            if (terms.creditor != open.creditor) refuse(call, "an offer answers the creditor of the call")
        }
        return Patch("propose", mapOf(id to Commits(terms, grant, actor, authority.over, respondsTo = respondsTo)), commitment = id).asVerb()
    }

    @InternalV3Api
    fun repost(c: WorkId, now: Long) = creating(now) { id, view ->
        val prior = view.get<Commits>(c)
        if (prior.state in OPEN ||
            !standingEditor(view, prior)
        ) {
            refuse(c, "only a closed commitment under standing terms may be reposted")
        }
        val terms = prior.terms.copy(
            debtor = null,
            creditorDecides =
            prior.terms.creditorDecides || (view.read(prior.creditor) as? Actor)?.role == ActorRole.PERSON
        )
        Patch(
            "repost", mapOf(id to Commits(terms, grant, actor, prior.scope, consented = true)),
            commitment = id, cites = listOf(c)
        ).asVerb()
    }

    fun commit(c: WorkId, now: Long) = submit(now) { view -> buildCommit(view, c) }

    internal fun buildCommit(view: View, c: WorkId): Patch {
        val x = view.get<Commits>(c)
        val debtor = x.debtor ?: refuse(c, "$c has no debtor yet")
        if (x.state != State.PROPOSED || x.expired(view.now)) refuse(c, "$c is not an open, timely proposal")
        if (!view.represents(actor, debtor, x.scope)) refuse(c, "only the debtor commits")
        if (!x.consented) refuse(c, "the creditor has not consented to $c")
        val ready = x.terms.antecedent?.let(view::holds) ?: true
        val agreed = if (ready) x.activate(view.now) else x.copy(state = State.CONDITIONAL)
        return Patch("commit", mapOf(c to agreed.copy(authority = grant)), commitment = c).asVerb()
    }

    fun decline(c: WorkId, reason: String, now: Long) = submit(now) { view -> buildDecline(view, c, reason, view.now) }

    internal fun buildDecline(view: View, c: WorkId, reason: String, now: Long): Patch {
        val x = view.get<Commits>(c)
        if (x.state != State.PROPOSED) refuse(c, "only a proposal can be declined")
        if (!view.represents(actor, x.debtor, x.scope) && !view.represents(actor, x.creditor, x.scope)) refuse(c, "only a party declines")
        return Patch("decline", mapOf(c to x.close(State.DECLINED, now, reason)), commitment = c).asVerb()
    }

    fun delegate(c: WorkId, terms: Terms, now: Long): Pair<WorkId, Outcome> {
        val link = store.allocate()
        return creating(now) { child, view -> buildDelegate(view, c, child, link, terms) }
    }

    internal fun buildDelegate(view: View, c: WorkId, child: WorkId, link: WorkId, terms: Terms): Patch {
        val parent = view.get<Commits>(c)
        if (parent.state !in LIVE) refuse(c, "only a live commitment delegates")
        if (!view.represents(actor, parent.debtor, parent.scope)) refuse(c, "only the debtor delegates")
        if (terms.creditor != parent.debtor) refuse(c, "the debtor of $c is the creditor of its delegation")
        if (!parent.terms.lease.containsAll(terms.lease)) refuse(c, "a delegated lease stays inside the parent's")
        return Patch(
            "delegate",
            mapOf(
                child to Commits(terms, grant, actor, parent.scope, consented = true, parent = c),
                link to Contributes(terms.consequent, parent.terms.consequent, parent.scope),
                c to parent.copy(delegates = parent.delegates + child),
            ),
            commitment = c,
        ).asVerb()
    }

    fun report(c: WorkId, content: String, now: Long, about: Set<WorkId> = emptySet()): Outcome =
        recordReport(c, content, now, about, confirmsDelivery = false).second

    @InternalV3Api
    fun reportDelivery(c: WorkId, content: String, now: Long, about: Set<WorkId>): Outcome =
        recordReport(c, content, now, about, confirmsDelivery = true).second

    @InternalV3Api
    fun recordReport(
        c: WorkId,
        content: String,
        now: Long,
        about: Set<WorkId>,
        confirmsDelivery: Boolean = false,
    ): Pair<WorkId, Outcome> {
        val attestation = store.allocate()
        val result = creating(now) { record, view ->
            buildReport(view, c, record, attestation, content, view.now, about, confirmsDelivery)
        }
        return result
    }

    internal fun buildReport(view: View, c: WorkId, record: WorkId, attestation: WorkId, content: String, now: Long, about: Set<WorkId>, confirmsDelivery: Boolean = false): Patch {
        val x = view.get<Commits>(c)
        val standing = confirmsDelivery && standingEditor(view, x)
        if (x.state != State.ACTIVE &&
            !(standing && x.state == State.CONDITIONAL)
        ) {
            refuse(c, "only an active commitment takes reports")
        }
        val delegated = x.delegates.any { child ->
            (view.read(child) as? Commits)?.let { it.state == State.ACTIVE && view.represents(actor, it.debtor, it.scope) } == true
        }
        if ((!view.represents(actor, x.debtor, x.scope) && !delegated && !standing) || (confirmsDelivery && !standing)) {
            refuse(c, "only the debtor or a delegate reports")
        }
        val verdict = view.accepted(x.terms)
        val timely = now <= x.dueAt
        val achieve = x.terms.temporal == Temporal.ACHIEVE
        val requiresQualifying = x.terms.commercialPolicy?.requireQualifyingDelivery == true
        val updated = when {
            x.acceptedAt != null || x.cureSince != null -> x
            achieve && !x.terms.creditorDecides && verdict == Truth.HOLDS && timely -> view.accept(x)
            achieve && x.terms.creditorDecides && timely && !x.inReview && !requiresQualifying ->
                x.copy(inReview = true, reviewSince = now, atRisk = false)
            else -> x.copy(atRisk = false)
        }
        val consequent = x.terms.consequent
        val target = view.get<Proposition>(consequent)
        val policy = target.evidencePolicy
        val eligible = policy == null &&
            view.eligibleToAttest(consequent, target, grant, view.get<Grants>(grant), actor)
        val receipt = policy?.kind == EvidenceKind.RECEIPT && policy.verifier == Store.ENGINE
        if (confirmsDelivery && !eligible && !receipt) refuse(consequent, "the reporter cannot attest delivery")
        val writes = mutableMapOf<WorkId, Element>(record to Record(contentDigest(content), actor, now, content, x.scope))
        if (eligible) {
            writes[attestation] =
                Attests(
                    record, x.terms.consequent, actor, if (confirmsDelivery) Truth.HOLDS else verdict,
                    view.bindInputs(consequent, about), view.snapshot.sequence, x.scope,
                    view.independence(actor, consequent), authority = grant,
                )
        }
        if (updated != x) writes[c] = updated
        return Patch("report", writes, commitment = c, cites = listOf(record)).renewing(setOf(c)).asVerb()
    }

    /** Submits a complete, pinned qualifying delivery that opens the commercial review window. */
    fun deliver(
        c: WorkId,
        delivery: QualifyingDelivery,
        now: Long,
        about: Set<WorkId> = emptySet(),
    ): Pair<WorkId, Outcome> = creating(now) { record, view ->
        buildDeliver(view, c, record, delivery, view.now, about)
    }

    internal fun buildDeliver(
        view: View,
        c: WorkId,
        record: WorkId,
        delivery: QualifyingDelivery,
        now: Long,
        about: Set<WorkId>,
    ): Patch {
        val x = view.get<Commits>(c)
        if (x.state != State.ACTIVE || x.inReview || x.disputeSince != null) {
            refuse(c, "only an active commitment outside review or dispute accepts qualifying delivery")
        }
        val delegated = x.delegates.any { child ->
            (view.read(child) as? Commits)?.let {
                it.state == State.ACTIVE && view.represents(actor, it.debtor, it.scope)
            } == true
        }
        if (!view.represents(actor, x.debtor, x.scope) && !delegated) {
            refuse(c, "only the debtor or an active delegate may submit qualifying delivery")
        }
        if (now > x.dueAt) refuse(c, "delivery timestamp exceeds effective deadline")
        validateQualifyingDelivery(c, x, delivery)
        val payload = delivery.canonicalContent()
        val updated = x.copy(
            inReview = true,
            reviewSince = now,
            atRisk = false,
            deliveryRevision = delivery.revision,
            lastDeliveryAt = now,
        )
        val writes = mapOf<WorkId, Element>(
            record to Record(contentDigest(payload), actor, now, payload, x.scope),
            c to updated,
        )
        val cited = (listOf(record) + about).distinct()
        return Patch("deliver", writes, commitment = c, cites = cited).renewing(setOf(c)).asVerb()
    }

    private fun validateQualifyingDelivery(c: WorkId, x: Commits, delivery: QualifyingDelivery) {
        if (!delivery.complete) refuse(c, "a qualifying delivery must be explicitly marked complete")
        if (delivery.revision <= x.lastRejectedRevision || delivery.revision <= x.deliveryRevision) {
            refuse(c, "delivery revision ${delivery.revision} must exceed prior revisions")
        }
        if (delivery.artifactDigests.isEmpty() ||
            delivery.artifactDigests.any { (k, v) -> k.isBlank() || v.isBlank() }
        ) {
            refuse(c, "a qualifying delivery requires pinned artifact digests")
        }
        val requiredCriteria = x.terms.commercialPolicy?.acceptanceCriteriaIds.orEmpty()
        for (criterionId in requiredCriteria) {
            if (delivery.criterionEvidenceRefs[criterionId].isNullOrBlank()) {
                refuse(c, "missing criterion evidence reference for $criterionId")
            }
        }
    }

    /** Rejects a delivery under review with criterion-cited typed defect references. */
    fun rejectDelivery(
        c: WorkId,
        defects: List<DefectReference>,
        now: Long,
        considered: List<WorkId> = emptyList(),
    ): Pair<WorkId, Outcome> = creating(now) { id, view ->
        buildRejectDelivery(view, id, c, defects, view.now, considered)
    }

    internal fun buildRejectDelivery(
        view: View,
        id: WorkId,
        c: WorkId,
        defects: List<DefectReference>,
        now: Long,
        considered: List<WorkId>,
    ): Patch {
        val authority = view.get<Grants>(grant)
        val target = view.get<Commits>(c)
        val vote = Decides(actor, c, grant, Stance.REJECT, considered, null, null, target.scope)
        val settled = view.authorizeVote(vote, authority, target)
        val writes = mutableMapOf<WorkId, Element>(id to vote)
        if (settled) {
            writes += Settlement(view, actor, grant, authority).rejectWithDefects(c, target, defects, now)
        }
        return Patch("reject-delivery", writes, commitment = c, cites = considered).asVerb()
    }

    /** Opens a formal dispute on a live commercial commitment, preserving funds until resolution. */
    fun openDispute(c: WorkId, reason: String, now: Long): Outcome = submit(now) { view ->
        val x = view.get<Commits>(c)
        if (x.state != State.ACTIVE) refuse(c, "only an active commitment can enter dispute")
        if (!view.represents(actor, x.debtor, x.scope) && !view.represents(actor, x.creditor, x.scope)) {
            refuse(c, "only a party opens a dispute")
        }
        if (reason.isBlank()) refuse(c, "a dispute requires a non-blank reason")
        val target = x.terms.arbiter ?: x.terms.commercialPolicy?.fallbackArbiter ?: x.creditor
        val disputed = x.copy(disputeSince = view.now).escalate(reason, view.now, setOf(target))
        Patch("dispute", mapOf(c to disputed), commitment = c).asVerb()
    }

    fun attest(proposition: WorkId, content: String, verdict: Truth, now: Long, about: Set<WorkId> = emptySet()): Pair<WorkId, Outcome> {
        val attestation = store.allocate()
        val (_, outcome) = creating(now) { record, view ->
            buildAttest(view, proposition, record, attestation, content, verdict, view.now, about)
        }
        return attestation to outcome
    }

    fun measure(proposition: WorkId, reading: Measurement, now: Long): Pair<WorkId, Outcome> {
        val attestation = store.allocate()
        val (_, outcome) = creating(now) { record, view ->
            buildMeasurement(view, proposition, record, attestation, reading)
        }
        return attestation to outcome
    }

    internal fun buildMeasurement(
        view: View,
        proposition: WorkId,
        record: WorkId,
        attestation: WorkId,
        reading: Measurement,
    ): Patch {
        val policy = view.get<Proposition>(proposition).evidencePolicy
        val verdict = reading.evaluate(policy) ?: refuse(proposition, "reading does not match the measurement policy")
        return buildAttest(
            view, proposition, record, attestation, reading.payload(), verdict, view.now, setOf(reading.subject), reading,
        )
    }

    internal fun buildAttest(
        view: View,
        proposition: WorkId,
        record: WorkId,
        attestation: WorkId,
        content: String,
        verdict: Truth,
        now: Long,
        about: Set<WorkId>,
        measurement: Measurement? = null,
    ): Patch {
        val target = view.get<Proposition>(proposition)
        val kind = target.evidencePolicy?.kind ?: EvidenceKind.DECISION
        if ((kind == EvidenceKind.MEASUREMENT) != (measurement != null)) {
            refuse(proposition, "a measurement requires a typed reading")
        }
        val authority = view.get<Grants>(grant)
        if (!view.eligibleToAttest(proposition, target, grant, authority, actor)) {
            if (Right.ATTEST !in authority.rights) refuse(grant, "the verifier needs ATTEST")
            refuse(proposition, "the verifier is outside the pool")
        }
        val level = view.independence(actor, proposition)
        return Patch(
            "attest",
            mapOf(
                record to Record(contentDigest(content), actor, now, content, target.scope),
                attestation to
                    Attests(
                        record, proposition, actor, verdict, view.bindInputs(proposition, about),
                        view.snapshot.sequence, target.scope, level, view.provenance(target, grant, about, level),
                        kind, grant, measurement,
                    ),
            ),
            cites = listOf(record),
            observation = true,
        ).asVerb()
    }

    fun withdraw(attestation: WorkId, now: Long) = creating(now) { id, view ->
        val prior = view.get<Attests>(attestation)
        if (actor != prior.verifier) refuse(attestation, "only the verifier withdraws evidence")
        Patch("withdraw", mapOf(id to Withdraws(attestation, actor, prior.scope)), observation = true).asVerb()
    }

    fun decide(
        choice: WorkId,
        stance: Stance,
        now: Long,
        considered: List<WorkId> = emptyList(),
        party: WorkId? = null,
        supersedes: WorkId? = null,
    ) = creating(now) { id, view -> buildDecide(view, id, choice, stance, view.now, considered, party, supersedes) }

    internal fun buildDecide(
        view: View,
        id: WorkId,
        choice: WorkId,
        stance: Stance,
        now: Long,
        considered: List<WorkId>,
        party: WorkId?,
        supersedes: WorkId?,
    ): Patch {
        val authority = view.get<Grants>(grant)
        val target = view.read(choice) ?: refuse(choice, "a decision needs an existing target")
        val vote = Decides(actor, choice, grant, stance, considered, party, supersedes, target.scope)
        val writes = mutableMapOf<WorkId, Element>(id to vote)
        supersedes?.let { old ->
            val previous = view.get<Decides>(old)
            if (previous.choice != choice) refuse(old, "$old decided something else")
            if (previous.decider != actor) refuse(old, "only ${previous.decider} supersedes $old")
        }
        val settled = view.authorizeVote(vote, authority, target)
        if (target is Commits) {
            val effects = Settlement(view, actor, grant, authority).settle(choice, target, stance, considered, now)
            if (settled) writes += effects
        }
        return Patch(
            "decide", writes,
            commitment = choice.takeIf {
                view.snapshot[it] is Commits
            },
            cites = considered
        ).asVerb()
    }

    private fun standingEditor(view: View, call: Commits): Boolean =
        Settlement(view, actor, grant, view.get(grant)).standingEditor(call)

    fun amend(c: WorkId, terms: Terms, now: Long) = submit(now) { view -> buildAmend(view, c, terms) }

    internal fun buildAmend(view: View, c: WorkId, terms: Terms): Patch =
        Settlement(view, actor, grant, view.get(grant)).amend(c, terms)

    fun release(c: WorkId, now: Long) = submit(now) { view -> buildRelease(view, c, view.now) }

    internal fun buildRelease(view: View, c: WorkId, now: Long): Patch {
        val x = view.get<Commits>(c)
        if (x.state !in OPEN && x.state != State.VIOLATED) refuse(c, "$c is already closed")
        if (!view.represents(actor, x.creditor, x.scope)) refuse(c, "only the creditor releases")
        val unbroken = x.state == State.ACTIVE && x.terms.temporal == Temporal.MAINTAIN &&
            x.terms.deadline == NEVER && now <= x.cureEnds && view.accepted(x.terms) == Truth.HOLDS
        return Patch("release", mapOf(c to x.close(if (unbroken) State.DISCHARGED else State.RELEASED, now)), commitment = c, exempt = setOf(c)).asVerb()
    }

    @InternalV3Api
    fun releaseUnderStandingTerms(c: WorkId, reason: String, now: Long) = submit(now) { view ->
        val call = view.get<Commits>(c)
        if ((call.state !in OPEN && call.state != State.VIOLATED) ||
            !standingEditor(view, call)
        ) {
            refuse(c, "only open work under standing terms may be released")
        }
        Patch(
            "release", mapOf(c to call.close(State.RELEASED, view.now, reason)),
            commitment = c, exempt = setOf(c),
        ).asVerb()
    }

    @InternalV3Api
    fun fail(c: WorkId, reason: String, now: Long) = creating(now) { record, view ->
        val x = view.get<Commits>(c)
        if (x.state !in OPEN) refuse(c, "$c is already closed")
        if (!view.represents(actor, x.debtor, x.scope)) refuse(c, "only the debtor reports a failure")
        val failure = Record(contentDigest(reason), actor, view.now, reason, x.scope)
        Patch(
            "fail", mapOf(c to x.close(State.VIOLATED, view.now, reason), record to failure),
            commitment = c, exempt = setOf(c), cites = listOf(record)
        ).asVerb()
    }.second

    fun cancel(c: WorkId, notice: String, now: Long) = submit(now) { view -> buildCancel(view, c, notice, view.now) }

    internal fun buildCancel(view: View, c: WorkId, notice: String, now: Long): Patch {
        val x = view.get<Commits>(c)
        if (x.state !in OPEN) refuse(c, "$c is not open")
        val withdrawing = view.represents(actor, x.debtor, x.scope) || (x.debtor == null && view.represents(actor, x.creditor, x.scope))
        if (!withdrawing) refuse(c, "only the debtor cancels")
        return Patch("cancel", mapOf(c to x.close(State.CANCELLED, now, notice)), commitment = c, exempt = setOf(c)).asVerb()
    }

    @InternalV3Api
    fun heartbeat(c: WorkId, now: Long): Outcome = submit(now) { view ->
        val owed = view.get<Commits>(c)
        if (actor != owed.debtor || owed.state !in LIVE ||
            owed.inReview
        ) {
            refuse(c, "only the working debtor can renew $c")
        }
        val source = view.get<Grants>(grant)
        if (owed.expired(view.now) || !view.canExercise(owed, actor) ||
            Right.WRITE !in effectiveRights(grant, source) || !view.snapshot.within(owed.scope, source.over)
        ) refuse(c, "inactive authority for $c")
        Patch("heartbeat", commitment = c).renewing(setOf(c)).asVerb()
    }

    @InternalV3Api
    fun lapseClaim(c: WorkId, due: Long, now: Long) = submit(now) { view ->
        val x = view.get<Commits>(c)
        if (actor != Store.ENGINE || grant != Store.ENGINE_GRANT) refuse(c, "only the scheduler expires a claim")
        if (x.state !in LIVE || view.now < due) refuse(c, "$c has no expired claim")
        reopenClaim(view, c, x, "lapse")
    }

    @InternalV3Api
    fun withdrawReviewClaim(c: WorkId, now: Long) = submit(now) { view ->
        val x = view.get<Commits>(c)
        if (x.state !in LIVE || !x.inReview ||
            !standingEditor(view, x)
        ) {
            refuse(c, "only work under standing review may be withdrawn")
        }
        reopenClaim(view, c, x.resumeAfterReview(view.now), "withdraw-review")
    }

    fun escalate(c: WorkId, to: WorkId, witness: String, now: Long) =
        submit(now) { view -> buildEscalate(view, c, to, witness, view.now) }

    internal fun buildEscalate(view: View, c: WorkId, to: WorkId, witness: String, now: Long): Patch {
        val x = view.get<Commits>(c)
        if (x.state != State.VIOLATED && x.state !in LIVE) refuse(c, "$c is ${x.state}")
        val party = actor == Store.ENGINE || view.represents(actor, x.debtor, x.scope) || view.represents(actor, x.creditor, x.scope)
        if (!party) refuse(c, "only a party escalates")
        return Patch("escalate", mapOf(c to x.escalate(witness, now, setOf(to))), commitment = c).asVerb()
    }

    fun consume(hold: WorkId, now: Long) = submit(now) { view ->
        buildSettlement(view, hold, "consume") { Allocation(consumed = it) }
    }

    fun releaseHold(hold: WorkId, now: Long) = submit(now) { view ->
        buildSettlement(view, hold, "release-hold") { Allocation(released = it) }
    }

    fun transfer(hold: WorkId, recipient: WorkId, now: Long) = submit(now) { view ->
        buildSettlement(view, hold, "transfer") { Allocation(transferred = it, recipient = recipient) }
    }

    fun settle(hold: WorkId, allocation: Allocation, now: Long) = submit(now) { view ->
        buildSettlement(view, hold, "settle") { allocation }
    }

    fun reserve(c: WorkId, resource: WorkId, amount: Long, from: Long, until: Long, now: Long) =
        creating(now) { id, view -> buildReserve(view, id, c, resource, amount, from, until) }

    internal fun buildReserve(view: View, id: WorkId, c: WorkId, resource: WorkId, amount: Long, from: Long, until: Long): Patch {
        validateReservation(Uses(c, resource, amount, from, until, grant, ROOT))
        val x = view.get<Commits>(c)
        if (x.state !in OPEN) refuse(c, "$c is closed")
        if (!view.represents(actor, x.debtor, x.scope) &&
            !view.represents(actor, x.creditor, x.scope)
        ) {
            refuse(c, "only a party reserves for $c")
        }
        return Patch("reserve", mapOf(id to Uses(c, resource, amount, from, until, grant, x.scope)), commitment = c).asVerb()
    }
}
