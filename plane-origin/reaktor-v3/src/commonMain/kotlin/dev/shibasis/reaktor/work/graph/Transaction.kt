@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.proof.Measurement
import dev.shibasis.reaktor.work.graph.resources.Allocation
import dev.shibasis.reaktor.work.graph.resources.buildSettlement
import kotlinx.coroutines.CompletableDeferred

class Retry : RuntimeException("retry until a read predicate changes")

class TxReadScope internal constructor(
    internal val working: Snapshot,
    val now: Long,
    private val budget: Int,
    private val rules: Rules,
) {
    internal val reads = PredicateSet()
    internal val waitReads = PredicateSet()

    val snapshot: Snapshot get() = working

    internal inline fun <R> reading(block: (View) -> R): R {
        val view = View(working, now, budget, rules)
        return try {
            block(view)
        } finally {
            reads.addAll(view.reads)
        }
    }

    fun read(id: WorkId): Element? = reading { it.read(id) }

    inline fun <reified T : Element> get(id: WorkId): T =
        read(id) as? T ?: refuse(id, "$id is not a ${T::class.simpleName}")

    fun incident(id: WorkId): List<WorkId> = reading { it.incident(id) }

    fun truth(proposition: WorkId): Truth = reading { it.truth(proposition) }

    fun holds(proposition: WorkId): Boolean = reading { it.holds(proposition) }

    fun accepted(terms: Terms): Truth = reading { it.accepted(terms) }

    fun actsFor(actor: WorkId, principal: WorkId?): Boolean = reading { it.actsFor(actor, principal) }

    // Escrow capacity reads enter waitReads rather than commit reads so commuting reservations
    // keep avoiding A2 conflicts while retry() still wakes on capacity changes or released holds.
    fun available(resource: WorkId, from: Long = now, until: Long = NEVER): Long {
        recordAvailable(working, resource, waitReads)
        return working.available(resource, from, until, now)
    }

    fun retry(): Nothing = throw Retry()

    fun guard(condition: Boolean) {
        if (!condition) retry()
    }

    fun <R> orElse(first: TxReadScope.() -> R, second: TxReadScope.() -> R): R =
        try {
            first()
        } catch (_: Retry) {
            second()
        }

    internal fun allWaitPredicates(): Set<Predicate> = unionPredicates(reads, waitReads)
}

class TxScope @InternalV3Api constructor(
    private val party: Party,
    base: Snapshot,
    now: Long,
    private val budget: Int,
    private val rules: Rules,
    private val workspace: Boolean = false,
) {
    val now: Long = if (workspace) party.graph.store.schedulerTime(now) else now
    private val store: Store get() = party.graph.store
    private val publicationRevision = base.sequence + 1
    private var working: Snapshot = base
    internal var reads = PredicateSet()
    internal var waitReads = PredicateSet()
    private var writes = LinkedHashMap<WorkId, Element>()
    private var merges = LinkedHashMap<WorkId, (Element) -> Element>()
    private var verbWrites = LinkedHashSet<WorkId>()
    private var exempt = LinkedHashSet<WorkId>()
    private var permissions = LinkedHashSet<WorkId>()
    private var cites = ArrayList<WorkId>()
    internal var renewed = LinkedHashSet<WorkId>()
    private var retired = LinkedHashSet<WorkId>()
    private var commitment: WorkId? = null
    private var steps = 0
    private var allObservations = true

    val snapshot: Snapshot get() = if (workspace) store.snapshot() else working

    @InternalV3Api
    fun <T> edit(block: TxScope.(WorkGraph) -> T): T = block(party.graph)

    private class Checkpoint(
        val working: Snapshot,
        val reads: PredicateSet,
        val waitReads: PredicateSet,
        val writes: LinkedHashMap<WorkId, Element>,
        val merges: LinkedHashMap<WorkId, (Element) -> Element>,
        val verbWrites: LinkedHashSet<WorkId>,
        val exempt: LinkedHashSet<WorkId>,
        val permissions: LinkedHashSet<WorkId>,
        val cites: ArrayList<WorkId>,
        val renewed: LinkedHashSet<WorkId>,
        val retired: LinkedHashSet<WorkId>,
        val commitment: WorkId?,
        val steps: Int,
        val allObservations: Boolean,
    )

    private fun checkpoint() = Checkpoint(
        working = working,
        reads = reads.copy(),
        waitReads = waitReads.copy(),
        writes = LinkedHashMap(writes),
        merges = LinkedHashMap(merges),
        verbWrites = LinkedHashSet(verbWrites),
        exempt = LinkedHashSet(exempt),
        permissions = LinkedHashSet(permissions),
        cites = ArrayList(cites),
        renewed = LinkedHashSet(renewed),
        retired = LinkedHashSet(retired),
        commitment = commitment,
        steps = steps,
        allObservations = allObservations,
    )

    private fun restore(saved: Checkpoint) {
        working = saved.working
        reads = saved.reads
        waitReads = saved.waitReads
        writes = saved.writes
        merges = saved.merges
        verbWrites = saved.verbWrites
        exempt = saved.exempt
        permissions = saved.permissions
        cites = saved.cites
        renewed = saved.renewed
        retired = saved.retired
        commitment = saved.commitment
        steps = saved.steps
        allObservations = saved.allObservations
    }

    private inline fun <R> reading(block: (View) -> R): R {
        val view = View(snapshot, now, budget, rules)
        return try {
            block(view)
        } finally {
            reads.addAll(view.reads)
        }
    }

    fun read(id: WorkId): Element? = reading { it.read(id) }

    inline fun <reified T : Element> get(id: WorkId): T =
        read(id) as? T ?: refuse(id, "$id is not a ${T::class.simpleName}")

    fun incident(id: WorkId): List<WorkId> = reading { it.incident(id) }

    fun truth(proposition: WorkId): Truth = reading { it.truth(proposition) }

    fun holds(proposition: WorkId): Boolean = reading { it.holds(proposition) }

    fun accepted(terms: Terms): Truth = reading { it.accepted(terms) }

    fun actsFor(actor: WorkId, principal: WorkId?): Boolean = reading { it.actsFor(actor, principal) }

    fun available(resource: WorkId, from: Long = now, until: Long = NEVER): Long {
        recordAvailable(snapshot, resource, waitReads)
        return snapshot.available(resource, from, until, now)
    }

    fun retry(): Nothing = throw Retry()

    fun guard(condition: Boolean) {
        if (!condition) retry()
    }

    private fun applyStep(patch: Patch, renew: WorkId? = null) {
        if (workspace) {
            party.submit(now) { patch.renewing(patch.renewed + setOfNotNull(renew)) }.requireAdmitted()
            return
        }
        val updates = working.resolve(patch)
        for ((id, element) in updates) {
            if (!patch.allowsVerbal(id) && (
                    element.family?.let { it in Store.VERBAL } == true ||
                        working[id]?.family?.let { it in Store.VERBAL } == true
                    )) {
                refuse(id, "a transaction must use the element's own verbs")
            }
        }
        val changes = updates.keys + patch.retired
        for (proof in writes.values.filterIsInstance<Attests>()) {
            if (proof.evidence in changes || proof.about.any { it in changes }) {
                val reason = "a proof input changed after verification"
                throw Refusal(Witness(Clause.GUARD, proof.proposition, reason = reason))
            }
        }
        val overlap = patch.retired.firstOrNull { it in writes || it in merges }
            ?: updates.keys.firstOrNull { it in retired }
        if (overlap != null) refuse(overlap, "$overlap cannot be written and retired in the same transaction")
        for ((id, element) in patch.writes) {
            writes[id] = element
            merges.remove(id)
            if (patch.byVerb) verbWrites += id else verbWrites -= id
        }
        for ((id, mergeFn) in patch.merges) {
            val written = writes[id]
            if (written != null) {
                writes[id] = mergeFn(written)
                if (!patch.byVerb) verbWrites -= id
            } else {
                val previous = merges[id]
                merges[id] = if (previous == null) mergeFn else { element -> mergeFn(previous(element)) }
                if (patch.byVerb) verbWrites += id else verbWrites -= id
            }
        }
        val transition = Transition(working.sequence + 1, patch.verb, party.actor, patch.commitment, patch.cites, now)
        working = working.apply(updates, transition, emptyMap(), null, patch.retired, setOfNotNull(renew))
        retired += patch.retired
        exempt += patch.exempt
        permissions += patch.permissions
        cites += patch.cites
        if (commitment == null) commitment = patch.commitment
        steps++
        allObservations = allObservations && patch.observation
        renew?.let { renewed += it }
    }

    private inline fun verbStep(renew: WorkId? = null, build: (View) -> Patch) {
        val patch = reading(build)
        applyStep(patch, renew)
    }

    fun add(element: Element): WorkId = store.allocate().also { id ->
        applyStep(Patch("add", mapOf(id to element)))
    }

    fun write(id: WorkId, permissions: Set<WorkId> = emptySet(), edit: (Element) -> Element) {
        val current = read(id) ?: refuse(id, "$id does not exist")
        applyStep(Patch("write", mapOf(id to edit(current)), permissions = permissions))
    }

    fun merge(id: WorkId, edit: (Element) -> Element) {
        applyStep(Patch("merge", merges = mapOf(id to edit)))
    }

    fun observe(id: WorkId, element: Element) = verbStep { party.buildObservation(it, id, element) }

    fun grant(
        to: WorkId,
        rights: Set<Right>,
        over: WorkId,
        condition: WorkId? = null,
        expiry: Long = NEVER,
        budget: Map<WorkId, Long> = emptyMap(),
        rule: DecisionRule = DecisionRule.Authority,
    ): WorkId = store.allocate().also { id ->
        verbStep { party.buildGrant(it, id, to, rights, over, condition, expiry, budget, rule) }
    }

    fun retire(ids: Set<WorkId>) = verbStep { party.buildRetire(it, ids) }

    fun revoke(target: WorkId) = verbStep { party.buildRevoke(it, target) }

    fun propose(terms: Terms, respondsTo: WorkId? = null): WorkId = store.allocate().also { id ->
        verbStep { party.buildPropose(it, id, terms, respondsTo) }
    }

    fun commit(c: WorkId) = verbStep { party.buildCommit(it, c) }

    fun decline(c: WorkId, reason: String) = verbStep { party.buildDecline(it, c, reason, now) }

    fun delegate(c: WorkId, terms: Terms): WorkId {
        val child = store.allocate()
        val link = store.allocate()
        verbStep { party.buildDelegate(it, c, child, link, terms) }
        return child
    }

    fun report(c: WorkId, content: String, about: Set<WorkId> = emptySet()) {
        val record = store.allocate()
        val attestation = store.allocate()
        verbStep(renew = c) { party.buildReport(it, c, record, attestation, content, now, about) }
    }

    fun attest(proposition: WorkId, content: String, verdict: Truth, about: Set<WorkId> = emptySet()): WorkId {
        val record = store.allocate()
        val attestation = store.allocate()
        verbStep { party.buildAttest(it, proposition, record, attestation, content, verdict, now, about) }
        return attestation
    }

    fun measure(proposition: WorkId, reading: Measurement): WorkId {
        val record = store.allocate()
        val attestation = store.allocate()
        verbStep { party.buildMeasurement(it, proposition, record, attestation, reading) }
        return attestation
    }

    fun decide(
        choice: WorkId,
        stance: Stance,
        considered: List<WorkId> = emptyList(),
        party: WorkId? = null,
        supersedes: WorkId? = null,
    ): WorkId = store.allocate().also { id ->
        verbStep { this.party.buildDecide(it, id, choice, stance, now, considered, party, supersedes) }
    }

    fun amend(c: WorkId, terms: Terms) = verbStep { party.buildAmend(it, c, terms) }

    fun release(c: WorkId) = verbStep { party.buildRelease(it, c, now) }

    fun cancel(c: WorkId, notice: String) = verbStep { party.buildCancel(it, c, notice, now) }

    fun escalate(c: WorkId, to: WorkId, witness: String) = verbStep { party.buildEscalate(it, c, to, witness, now) }

    fun settle(hold: WorkId, allocation: Allocation) = verbStep { view ->
        party.buildSettlement(view, hold, "settle") { allocation }
    }

    fun consume(hold: WorkId) = verbStep { view ->
        party.buildSettlement(view, hold, "consume") { Allocation(consumed = it) }
    }

    fun releaseHold(hold: WorkId) = verbStep { view ->
        party.buildSettlement(view, hold, "release-hold") { Allocation(released = it) }
    }

    fun transfer(hold: WorkId, recipient: WorkId) = verbStep { view ->
        party.buildSettlement(view, hold, "transfer") { Allocation(transferred = it, recipient = recipient) }
    }

    fun reserve(c: WorkId, resource: WorkId, amount: Long, from: Long, until: Long): WorkId = store.allocate().also {
            id
        ->
        verbStep { party.buildReserve(it, id, c, resource, amount, from, until) }
    }

    fun <R> orElse(first: TxScope.() -> R, second: TxScope.() -> R): R {
        val saved = checkpoint()
        return try {
            if (workspace) party.graph.savepoint { first() } else first()
        } catch (_: Retry) {
            val branchReads = reads.copy()
            val branchWait = waitReads.copy()
            restore(saved)
            reads.addAll(branchReads)
            waitReads.addAll(branchWait)
            second()
        } catch (_: Refusal) {
            val branchReads = reads.copy()
            val branchWait = waitReads.copy()
            restore(saved)
            reads.addAll(branchReads)
            waitReads.addAll(branchWait)
            second()
        }
    }

    internal fun allWaitPredicates(): Set<Predicate> = unionPredicates(reads, waitReads)

    internal fun toPatch(verb: String, explicitCommitment: WorkId?): Patch = Patch(
        verb = verb,
        writes = writes.mapValues { (_, element) ->
            if (element !is Attests) return@mapValues element
            val origin = element.provenance
            element.copy(
                atRevision = minOf(publicationRevision, element.atRevision),
                provenance = origin?.copy(subjectRevision = minOf(publicationRevision, origin.subjectRevision)),
            )
        },
        merges = LinkedHashMap(merges),
        commitment = explicitCommitment ?: commitment,
        cites = cites.toList(),
        exempt = exempt.toSet(),
        permissions = permissions.toSet(),
        observation = steps > 0 && allObservations,
    ).withVerbWrites(verbWrites.toSet()).removing(retired).renewing(renewed)
}

private fun recordAvailable(snapshot: Snapshot, resource: WorkId, target: PredicateSet) {
    target.add(resource.predicate)
    target.add(resource.dependents)
    for (holdId in snapshot.holdsOn(resource)) {
        target.add(holdId.predicate)
        (snapshot[holdId] as? Uses)?.let { target.add(it.commitment.predicate) }
    }
}

private fun unionPredicates(first: PredicateSet, second: PredicateSet): Set<Predicate> =
    PredicateSet().apply {
        addAll(first)
        addAll(second)
    }.toSet()

internal suspend fun Store.awaitPredicates(base: Snapshot, predicates: Set<Predicate>) {
    check(predicates.isNotEmpty()) { "retry() called without reading any predicate" }
    val woken = CompletableDeferred<Unit>()
    val handle = watchPredicates(predicates) { _, _ -> woken.complete(Unit) }
    try {
        val latest = snapshot()
        if (latest.sequence != base.sequence && predicates.any { latest.changedSince(base, it) }) return
        woken.await()
    } finally {
        handle.cancel()
    }
}

suspend fun <T> Store.await(now: () -> Long, query: TxReadScope.() -> T): T {
    while (true) {
        val snap = snapshot()
        val scope = TxReadScope(snap, schedulerTime(now()), budget, rules)
        try {
            return scope.query()
        } catch (_: Retry) {
            awaitPredicates(snap, scope.allWaitPredicates())
        }
    }
}

private class RetryEscape(val base: Snapshot, val predicates: Set<Predicate>) : RuntimeException()

fun <T> Party.trialTransact(
    verb: String,
    now: Long,
    base: Snapshot? = null,
    commitment: WorkId? = null,
    block: TxScope.() -> T,
): Pair<T?, Outcome> {
    var result: T? = null
    return try {
        val outcome = graph.store.trial(
            Submission(actor, grant, now, { view ->
                result = null
                val tx = TxScope(this, view.snapshot, view.now, graph.store.budget, graph.store.rules)
                result = try {
                    tx.block()
                } catch (_: Retry) {
                    throw RetryEscape(view.snapshot, tx.allWaitPredicates())
                }
                view.reads.addAll(tx.reads)
                tx.toPatch(verb, commitment)
            }, base = base),
        )
        (if (outcome is Outcome.Admitted) result else null) to outcome
    } catch (_: RetryEscape) {
        null to Outcome.Refused(Witness(Clause.GUARD, reason = "precondition not met (retry)"))
    }
}

fun <T> Party.transact(
    verb: String,
    now: Long,
    key: WorkId? = null,
    commitment: WorkId? = null,
    maxFreshnessRetries: Int = 8,
    irrevocableAfter: Int = 3,
    block: TxScope.() -> T,
): Pair<T?, Outcome> {
    var result: T? = null
    val outcome = try {
        graph.store.submitResilient(
            Submission(actor, grant, now, { view ->
                result = null
                val tx = TxScope(this, view.snapshot, view.now, graph.store.budget, graph.store.rules)
                result = try {
                    tx.block()
                } catch (_: Retry) {
                    throw RetryEscape(view.snapshot, tx.allWaitPredicates())
                }
                view.reads.addAll(tx.reads)
                tx.toPatch(verb, commitment)
            }, key = key),
            maxFreshnessRetries = maxFreshnessRetries,
            irrevocableAfter = irrevocableAfter,
        )
    } catch (_: RetryEscape) {
        return null to Outcome.Refused(Witness(Clause.GUARD, reason = "precondition not met (retry)"))
    }
    if (outcome is Outcome.Admitted) {
        return result to outcome
    }
    return null to outcome
}

suspend fun <T> Party.transactAwaiting(
    verb: String,
    now: () -> Long,
    key: WorkId? = null,
    commitment: WorkId? = null,
    maxFreshnessRetries: Int = 8,
    irrevocableAfter: Int = 3,
    block: TxScope.() -> T,
): Pair<T?, Outcome> {
    while (true) {
        val at = now()
        var result: T? = null
        try {
            val outcome = graph.store.submitResilientSuspending(
                Submission(actor, grant, at, { view ->
                    result = null
                    val tx = TxScope(this, view.snapshot, view.now, graph.store.budget, graph.store.rules)
                    result = try {
                        tx.block()
                    } catch (_: Retry) {
                        throw RetryEscape(view.snapshot, tx.allWaitPredicates())
                    }
                    view.reads.addAll(tx.reads)
                    tx.toPatch(verb, commitment)
                }, key = key),
                maxFreshnessRetries = maxFreshnessRetries,
                irrevocableAfter = irrevocableAfter,
            )
            if (outcome is Outcome.Admitted) {
                return result to outcome
            }
            return null to outcome
        } catch (escaped: RetryEscape) {
            graph.store.awaitPredicates(escaped.base, escaped.predicates)
        }
    }
}
