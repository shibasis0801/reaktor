@file:OptIn(ExperimentalAtomicApi::class, InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.migrateHistory
import dev.shibasis.reaktor.work.graph.hash.replayVerified
import dev.shibasis.reaktor.work.graph.hash.seal
import dev.shibasis.reaktor.work.graph.privacy.ScopedReadView
import dev.shibasis.reaktor.work.graph.privacy.validPrivateWrite
import dev.shibasis.reaktor.work.graph.runtime.DeliveryQueue
import dev.shibasis.reaktor.work.graph.runtime.awaitIrrevocableTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock

enum class Clause { VALIDITY, FRESHNESS, AUTHORITY, LEASE, GUARD }

data class Witness(
    val clause: Clause,
    val predicate: WorkId? = null,
    val commitment: WorkId? = null,
    val holder: WorkId? = null,
    val creditor: WorkId? = null,
    val reason: String = "",
)

class Refusal(val witness: Witness) : RuntimeException(witness.reason)

sealed interface Outcome {
    data class Admitted(val revision: Long) : Outcome
    data class Refused(val witness: Witness) : Outcome
}

@InternalV3Api
fun Outcome.requireAdmitted() = when (this) {
    is Outcome.Admitted -> revision
    is Outcome.Refused -> throw Refusal(witness)
}

fun interface Change {
    fun build(view: View): Patch
}

fun interface Query {
    fun evaluate(view: View): Truth
}

class Check(val name: String, val query: Query)

fun interface Law {
    fun admit(patch: Patch, before: View, after: View): Witness?
}

class Submission(
    val actor: WorkId,
    val grant: WorkId,
    val now: Long,
    val change: Change,
    val key: WorkId? = null,
    val base: Snapshot? = null,
    val budget: Int? = null,
)

sealed interface Event {
    data class AtRisk(val commitment: WorkId, val debtor: WorkId?, val creditor: WorkId) : Event
}

class Committed(val entry: JournalEntry, val touched: Set<Predicate>, val events: List<Event>) {
    val at: Long get() = entry.transition.at
}

fun interface Listener {
    fun committed(snapshot: Snapshot, commit: Committed)
}

fun interface WatchHandle {
    fun cancel()
}

private class PredicateWatch(
    val predicates: Set<Predicate>,
    val wake: (Snapshot, Set<Predicate>) -> Unit,
) {
    val active = AtomicBoolean(true)
}

private class IrrevocableTicket(
    val id: Long,
    val ready: CompletableDeferred<Unit>? = null,
) {
    val cancelled = AtomicBoolean(false)
}

private class HeadState(
    val snapshot: Snapshot,
    val holder: Long? = null,
    val queue: List<IrrevocableTicket> = emptyList(),
)

private class Published(val snapshot: Snapshot, val commit: Committed)

private class Guarded(val evaluated: Set<WorkId>, val observed: Map<WorkId, Set<Predicate>>, val atRisk: Map<WorkId, Element>, val events: List<Event>)

private class Prepared(
    val sub: Submission,
    val base: Snapshot,
    val view: View,
    val patch: Patch,
    val guarded: Guarded,
    val updates: Map<WorkId, Element>,
)

internal inline fun <T> AtomicReference<T>.update(change: (T) -> T) {
    while (true) {
        val old = load()
        if (compareAndSet(old, change(old))) return
    }
}

class Store(
    val checks: List<Check> = emptyList(),
    val budget: Int = 10_000,
    initial: Snapshot = genesis(),
    val rules: Rules = Rules.NONE,
    private val journal: Journal? = null,
    val laws: List<Law> = emptyList(),
    private val maxPublicationEntries: Int = 8192,
    /** Owner-supplied sampling policy. A wall or virtual clock ignores the untrusted request hint. */
    private val clock: ((Long) -> Long)? = null,
) {
    init {
        require(maxPublicationEntries in 1 until Int.MAX_VALUE)
    }

    private val head = AtomicReference(HeadState(initial))
    private val tickets = AtomicLong(1L)
    private val slots = AtomicInt(initial.highestSlot() + 1)
    private val listeners = AtomicReference(emptyList<Listener>())
    private val restores = AtomicReference(emptyList<(Snapshot, WorkGraph.Schedule?) -> Unit>())
    private val predicateWatches = AtomicReference(emptyMap<Predicate, List<PredicateWatch>>())
    private val waiting = AtomicReference(emptyList<Submission>())
    private val logicalTime = AtomicLong(initial.transitions().maxOfOrNull { it.at } ?: 0)
    private val failureCount = AtomicLong(0)
    private val failureHandler = AtomicReference<((Committed, Throwable) -> Unit)?>(null)
    private val delivery = DeliveryQueue(initial.sequence + 1, ::reportFailure, ::deliver)
    val hasher: Hasher = journal?.hasher ?: Hasher.SHA256

    /** Counts each failed callback, including failures before a handler is installed. */
    val observerFailureCount: Long get() = failureCount.load()

    /** Diagnostics run on the ordered drainer after publication, outside the writer reservation. */
    fun onObserverFailure(handler: ((Committed, Throwable) -> Unit)?) = failureHandler.store(handler)

    private fun reportFailure(published: Published, cause: Throwable) {
        failureCount.fetchAndAdd(1)
        failureHandler.load()?.invoke(published.commit, cause)
    }

    /** Without a source the engine drives logical time. Only its scheduler may advance the store by a hint. */
    fun clock(): Long = advanceClock(clock?.invoke(observedTime) ?: Clock.System.now().toEpochMilliseconds())

    internal fun schedulerTime(hint: Long): Long = maxOf(observedTime, clock?.invoke(hint) ?: hint)

    private fun admissionTime(submission: Submission): Long {
        val engine = submission.actor == ENGINE && submission.grant == ENGINE_GRANT
        val sampled = clock?.invoke(submission.now) ?: if (engine) submission.now else observedTime
        return maxOf(observedTime, sampled)
    }

    /** High-water mark for expiry checks that must not advance the store clock. */
    val observedTime: Long get() = logicalTime.load()

    internal fun advanceClock(proposed: Long): Long {
        while (true) {
            val before = logicalTime.load()
            val next = maxOf(before, proposed)
            if (logicalTime.compareAndSet(before, next)) return next
        }
    }

    /** Trusted host access. Give a remote principal only a [readView] bound to its authenticated identity. */
    fun snapshot(): Snapshot = head.load().snapshot

    fun readView(actor: WorkId, grant: WorkId, scope: WorkId) = ScopedReadView(this, actor, grant, scope)

    fun allocate(): WorkId = WorkId(slots.fetchAndAdd(1))

    internal fun <T> savepoint(block: () -> T): T {
        val staged = journal as? StagedJournal ?: error("Savepoints require a staged store")
        val at = snapshot()
        val slot = slots.load()
        val before = staged.entries.size
        val refusal = staged.refusal
        val pending = waiting.load()
        val time = observedTime
        try {
            val result = block()
            staged.refusal?.let { if (it !== refusal) throw Refusal(it) }
            return result
        } catch (error: Throwable) {
            staged.restore(before, refusal)
            waiting.store(pending)
            logicalTime.store(time)
            reset(at, slot)
            throw error
        }
    }

    /** Refuse the whole publication, including when a caller ignores the individual outcome. */
    private fun requirePublicationSpace(count: Int) {
        val staged = journal as? StagedJournal ?: return
        if (staged.publication == null || count <= maxPublicationEntries - staged.entries.size) return
        val witness = Witness(Clause.VALIDITY, reason = "Publication exceeds $maxPublicationEntries transitions")
        staged.record(Outcome.Refused(witness))
        throw Refusal(witness)
    }

    @InternalV3Api
    fun loadHistory(entries: List<JournalEntry>) {
        require(journal is StagedJournal) { "History import requires a staged store" }
        val before = snapshot()
        if (entries.isEmpty()) return
        requirePublicationSpace(entries.size)
        val staged = migrateHistory(before, entries, journal.publication, hasher)
        val after = replay(staged, before, hasher, laws, rules)
        staged.forEach(journal::append)
        advanceClock(staged.maxOf { it.transition.at })
        reset(after, after.highestSlot() + 1)
    }

    /** A stable listener/watch target. Only the durable owner can advance this read-only graph. */
    @InternalV3Api
    class Publications(initial: Snapshot) {
        private val reader = Store(initial = initial, journal = object : Journal {
            override fun append(entry: JournalEntry) = error("Use the durable writer to submit changes")
        })
        val graph = WorkGraph(reader, trackLiveness = false)

        fun publish(after: Snapshot, commits: List<Committed>, schedule: WorkGraph.Schedule? = null) {
            val before = reader.snapshot()
            if (after.sequence <= before.sequence) return
            reader.advanceClock(after.transition(after.sequence)?.at ?: 0L)
            reader.reset(after, after.highestSlot() + 1, schedule)
            for (commit in commits) {
                if (commit.entry.revision > before.sequence) reader.deliver(Published(after, commit))
            }
        }
    }

    internal fun onRestore(restore: (Snapshot, WorkGraph.Schedule?) -> Unit) =
        restores.update { it + restore }

    private fun reset(snapshot: Snapshot, slot: Int, schedule: WorkGraph.Schedule? = null) {
        head.update { HeadState(snapshot, it.holder, it.queue) }
        slots.store(slot)
        delivery.reset(snapshot.sequence + 1)
        restores.load().forEach { it(snapshot, schedule) }
    }
    fun listen(listener: Listener) = listeners.update { it + listener }
    fun forget(listener: Listener) = listeners.update { it - listener }
    fun pending(): List<Submission> = waiting.load()
    fun view(now: Long, snapshot: Snapshot = snapshot()) = View(snapshot, schedulerTime(now), rules = rules)
    fun evaluate(
        proposition: WorkId,
        now: Long,
        snapshot: Snapshot = snapshot(),
    ) = snapshot.evaluate(proposition, schedulerTime(now), budget, rules)

    fun watch(ids: Set<WorkId>, wake: (Snapshot, Set<WorkId>) -> Unit): Listener =
        Listener { snapshot, commit ->
            val touched = (commit.entry.writes.mapTo(HashSet()) { it.id } + commit.entry.retired) intersect ids
            if (touched.isNotEmpty()) wake(snapshot, touched)
        }.also(::listen)

    fun watchPredicates(predicates: Set<Predicate>, wake: (Snapshot, Set<Predicate>) -> Unit): WatchHandle {
        if (predicates.isEmpty()) return WatchHandle {}
        val entry = PredicateWatch(predicates, wake)
        predicateWatches.update { current ->
            val next = HashMap(current)
            for (predicate in predicates) next[predicate] = (next[predicate] ?: emptyList()) + entry
            next
        }
        return WatchHandle {
            if (!entry.active.compareAndSet(expectedValue = true, newValue = false)) return@WatchHandle
            predicateWatches.update { current ->
                val next = HashMap(current)
                for (predicate in predicates) {
                    val remaining = next[predicate]?.filter { it !== entry }.orEmpty()
                    if (remaining.isEmpty()) next.remove(predicate) else next[predicate] = remaining
                }
                next
            }
        }
    }

    fun submit(submission: Submission): Outcome = admit(submission, publish = true).recordRefusal()

    private fun Outcome.recordRefusal(): Outcome = (journal as? StagedJournal)?.record(this) ?: this

    fun submitIrrevocable(submission: Submission): Outcome = admitIrrevocable(submission).recordRefusal()

    private fun admitIrrevocable(submission: Submission): Outcome {
        val (ticket, base) = acquireIrrevocableSync()
        val (outcome, published) = try {
            admitCore(submission, publish = true, irrevocableTicket = ticket.id, pinnedBase = base)
        } finally {
            releaseIrrevocable(ticket.id)
        }
        if (published != null) notifyCommitted(published)
        return outcome
    }

    fun submitResilient(
        submission: Submission,
        maxFreshnessRetries: Int = 8,
        irrevocableAfter: Int = 3,
    ): Outcome {
        require(submission.base == null) { "submitResilient requires a live base snapshot (base = null)" }
        var attempts = 0
        while (true) {
            val outcome = if (attempts >=
                irrevocableAfter
            ) {
                admitIrrevocable(submission)
            } else {
                admit(submission, publish = true)
            }
            if (outcome !is Outcome.Refused ||
                outcome.witness.clause != Clause.FRESHNESS
            ) {
                return outcome.recordRefusal()
            }
            if (attempts >= maxFreshnessRetries) return outcome.recordRefusal()
            attempts++
        }
    }

    suspend fun submitIrrevocableSuspending(submission: Submission): Outcome =
        admitIrrevocableSuspending(submission).recordRefusal()

    private suspend fun admitIrrevocableSuspending(submission: Submission): Outcome {
        val (ticket, base) = acquireIrrevocableSuspending()
        val (outcome, published) = try {
            admitCore(submission, publish = true, irrevocableTicket = ticket.id, pinnedBase = base)
        } finally {
            releaseIrrevocable(ticket.id)
        }
        if (published != null) notifyCommitted(published)
        return outcome
    }

    suspend fun submitResilientSuspending(
        submission: Submission,
        maxFreshnessRetries: Int = 8,
        irrevocableAfter: Int = 3,
    ): Outcome {
        require(submission.base == null) { "submitResilientSuspending requires a live base snapshot (base = null)" }
        var attempts = 0
        while (true) {
            val outcome = if (attempts >= irrevocableAfter) {
                admitIrrevocableSuspending(submission)
            } else {
                while (head.load().holder != null) yield()
                admit(submission, publish = true)
            }
            if (outcome !is Outcome.Refused ||
                outcome.witness.clause != Clause.FRESHNESS
            ) {
                return outcome.recordRefusal()
            }
            if (attempts >= maxFreshnessRetries) return outcome.recordRefusal()
            attempts++
        }
    }

    fun trial(submission: Submission): Outcome = admit(submission, publish = false)

    fun verify(budget: Int = Int.MAX_VALUE): List<Outcome> =
        waiting.exchange(emptyList()).map {
            submit(Submission(it.actor, it.grant, it.now, it.change, it.key, budget = budget))
        }

    private fun nextTurn(queue: List<IrrevocableTicket>): Pair<IrrevocableTicket?, List<IrrevocableTicket>> {
        var index = 0
        while (index < queue.size && queue[index].cancelled.load()) index++
        if (index >= queue.size) return null to emptyList()
        return queue[index] to queue.drop(index + 1)
    }

    private fun enqueueIrrevocable(): Pair<IrrevocableTicket, Snapshot?> {
        val id = tickets.fetchAndAdd(1L)
        var waiting: IrrevocableTicket? = null
        while (true) {
            val state = head.load()
            if (state.holder == null) {
                val next = HeadState(state.snapshot, holder = id, queue = state.queue)
                if (head.compareAndSet(state, next)) {
                    return IrrevocableTicket(id) to state.snapshot
                }
            } else {
                val ticket = waiting ?: IrrevocableTicket(id, CompletableDeferred()).also { waiting = it }
                val next = HeadState(state.snapshot, holder = state.holder, queue = state.queue + ticket)
                if (head.compareAndSet(state, next)) return ticket to null
            }
        }
    }

    private fun acquireIrrevocableSync(): Pair<IrrevocableTicket, Snapshot> {
        val (ticket, immediate) = enqueueIrrevocable()
        if (immediate != null) return ticket to immediate
        var acquired = false
        try {
            requireNotNull(ticket.ready).awaitIrrevocableTurn()
            acquired = true
            return ticket to head.load().snapshot
        } finally {
            if (!acquired) cancelIrrevocable(ticket)
        }
    }

    private suspend fun acquireIrrevocableSuspending(): Pair<IrrevocableTicket, Snapshot> {
        val (ticket, immediate) = enqueueIrrevocable()
        if (immediate != null) return ticket to immediate
        try {
            requireNotNull(ticket.ready).await()
        } catch (cancel: CancellationException) {
            cancelIrrevocable(ticket)
            throw cancel
        }
        return ticket to head.load().snapshot
    }

    private fun releaseIrrevocable(ticketId: Long) {
        while (true) {
            val state = head.load()
            if (state.holder != ticketId) return
            val (promoted, rest) = nextTurn(state.queue)
            val next = HeadState(state.snapshot, holder = promoted?.id, queue = rest)
            if (head.compareAndSet(state, next)) {
                promoted?.ready?.complete(Unit)
                return
            }
        }
    }

    private fun cancelIrrevocable(ticket: IrrevocableTicket) {
        ticket.cancelled.store(true)
        while (true) {
            val state = head.load()
            if (state.holder == ticket.id) {
                releaseIrrevocable(ticket.id)
                return
            }
            if (state.queue.none { it.id == ticket.id }) return
            val next = HeadState(
                state.snapshot, holder = state.holder,
                queue = state.queue.filter {
                    it.id != ticket.id
                }
            )
            if (head.compareAndSet(state, next)) return
        }
    }

    private fun notifyCommitted(published: Published) = delivery.offer(published.commit.entry.revision, published)

    private fun deliver(published: Published) {
        notifyWatches(published)
        for (listener in listeners.load()) {
            delivery.observe(published) { listener.committed(published.snapshot, published.commit) }
        }
    }

    private fun notifyWatches(published: Published) {
        val touched = published.commit.touched
        val index = predicateWatches.load()
        if (index.isEmpty() || touched.isEmpty()) return
        val matched = LinkedHashMap<PredicateWatch, MutableSet<Predicate>>()
        for (predicate in touched) {
            val watchers = index[predicate] ?: continue
            for (watcher in watchers) {
                if (watcher.active.load()) matched.getOrPut(watcher) { LinkedHashSet() }.add(predicate)
            }
        }
        for ((watcher, hit) in matched) {
            if (watcher.active.load()) delivery.observe(published) { watcher.wake(published.snapshot, hit) }
        }
    }

    private fun admit(sub: Submission, publish: Boolean): Outcome {
        val (outcome, published) = admitCore(sub, publish, irrevocableTicket = null, pinnedBase = null)
        if (published != null) notifyCommitted(published)
        return outcome
    }

    private fun transition(at: Snapshot, patch: Patch, sub: Submission) =
        Transition(
            at.sequence + 1, patch.verb, sub.actor, patch.commitment, patch.cites, sub.now,
            (journal as? StagedJournal)?.publication ?: (at.revision + 1).takeIf { at.revision != at.sequence }
        )

    private fun admitCore(
        submission: Submission,
        publish: Boolean,
        irrevocableTicket: Long?,
        pinnedBase: Snapshot?,
    ): Pair<Outcome, Published?> {
        val initial = snapshot()
        submission.key?.let { key -> initial.admitted(key)?.let { return Outcome.Admitted(it) to null } }
        val base = submission.base ?: pinnedBase ?: initial
        val now = admissionTime(submission)
        val prepared = try {
            prepare(submission.at(now), base, publish)
        } catch (refusal: Refusal) {
            return Outcome.Refused(refusal.witness) to null
        }
        val acquired = if (publish && irrevocableTicket == null) acquireIrrevocableSync().first else null
        val owned = irrevocableTicket ?: acquired?.id
        try {
            val current = snapshot()
            submission.key?.let { key -> current.admitted(key)?.let { return Outcome.Admitted(it) to null } }
            val latest = admissionTime(submission)
            val ready = if (latest <= now) prepared else prepare(submission.at(latest), base, publish)
            return commit(ready, current, publish, owned)
        } catch (refusal: Refusal) {
            return Outcome.Refused(refusal.witness) to null
        } finally {
            acquired?.let { releaseIrrevocable(it.id) }
        }
    }

    private fun Submission.at(now: Long) =
        if (this.now == now) this else Submission(actor, grant, now, change, key, base, budget)

    private fun prepare(sub: Submission, base: Snapshot, publish: Boolean): Prepared {
        val view = View(base, sub.now, rules = rules)
        val patch = sub.change.build(view)
        val updates = base.resolve(patch)
        if ((patch.exempt.isNotEmpty() || patch.observation) && !patch.trusted) {
            refuse(patch.commitment, "raw patches cannot exempt guards or declare observations")
        }
        validateScopes(updates, base)
        updates.values.filterIsInstance<Uses>().forEach(::validateReservation)
        unrewritten(updates, base)
        families(sub, patch, updates, base, view)
        retirement(sub, patch, updates, base)
        authority(sub, patch, updates, base)?.let { throw Refusal(it) }
        val touched = base.touched(updates, patch.retired)
        val guarded = if (needsCandidate(updates, touched, base)) {
            val candidate = base.apply(updates, transition(base, patch, sub), emptyMap(), null, patch.retired, patch.renewed, touched)
            validity(patch, base, candidate, view, sub.now)
            guard(sub, patch, touched, base, candidate, view, publish)
        } else {
            Guarded(emptySet(), emptyMap(), emptyMap(), emptyList())
        }
        return Prepared(sub, base, view, patch, guarded, updates)
    }

    private fun needsCandidate(updates: Map<WorkId, Element>, touched: Set<Predicate>, base: Snapshot) =
        checks.isNotEmpty() || laws.isNotEmpty() || updates.values.any { it is Commits && it.state in LIVE } ||
            touched.any { base.guardsOf(it).isNotEmpty() }

    private fun commit(
        prepared: Prepared,
        current: Snapshot,
        publish: Boolean,
        owned: Long?,
    ): Pair<Outcome, Published?> {
        val (sub, patch, guarded) = Triple(prepared.sub, prepared.patch, prepared.guarded)
        val base = prepared.base
        val updates = if (current === base) prepared.updates else current.resolve(patch)
        val writes = if (guarded.atRisk.isEmpty()) updates else updates + guarded.atRisk
        if (current !== base) validateRebase(prepared, writes, current)
        val touched = current.touched(writes, patch.retired)
        val created = patch.writes.keys.filterTo(HashSet()) { base[it] == null }
        val refusal = freshness(prepared.view, touched, base, current, guarded, created, patch.exempt)
            ?: authority(sub, patch, writes, current)
            ?: lease(sub, patch, current)
        if (refusal != null) return Outcome.Refused(refusal) to null
        if (publish) requirePublicationSpace(1)
        val transition = transition(current, patch, sub)
        val entry = JournalEntry(
            transition,
            writes.map { (id, element) -> Write(id, element) },
            guarded.observed.map { (commitment, predicates) -> Observed(commitment, predicates.sortedBy { it.index }) },
            sub.key,
            patch.retired.sortedBy { it.slot },
            patch.renewed.sortedBy { it.slot },
        ).seal(current.journalDigest, hasher)
        val next = current.apply(entry)
        if (laws.isNotEmpty() && (current !== base || guarded.atRisk.isNotEmpty() || patch.merges.isNotEmpty())) {
            // A rebase, merge or guard can change the write set after initial admission.
            val resolved = Patch(patch.verb, writes, commitment = patch.commitment, cites = patch.cites)
                .removing(patch.retired).renewing(patch.renewed)
            validity(resolved, current, next, View(current, sub.now, rules = rules), sub.now)
        }
        if (!publish) return Outcome.Admitted(next.revision) to null
        journal?.append(entry)
        advanceClock(sub.now)
        head.update { latest ->
            check(latest.snapshot === current && latest.holder == owned) { "Writer reservation was lost" }
            HeadState(next, latest.holder, latest.queue)
        }
        return Outcome.Admitted(next.revision) to Published(next, Committed(entry, touched, guarded.events))
    }

    private fun validateRebase(prepared: Prepared, writes: Map<WorkId, Element>, current: Snapshot) {
        val base = prepared.base
        val removed = (writes.keys.asSequence() + writes.values.asSequence().flatMap { it.references() })
            .firstOrNull { base[it] != null && current[it] == null }
        val replaced = writes.keys.firstOrNull { base[it] == null && current[it] != null }
        val conflict = removed ?: replaced
        if (conflict != null) throw Refusal(Witness(Clause.FRESHNESS, conflict, reason = "$conflict changed identity"))
        unrewritten(writes, current)
        validateScopes(writes, current)
        writes.values.filterIsInstance<Uses>().forEach(::validateReservation)
        val merges = prepared.patch.merges
        if (merges.isNotEmpty()) {
            val view = View(current, prepared.sub.now, rules = rules)
            families(prepared.sub, prepared.patch, merges.keys.associateWith(writes::getValue), current, view)
        }
        retirement(prepared.sub, prepared.patch, writes, current)
    }

    private fun retirement(sub: Submission, patch: Patch, updates: Map<WorkId, Element>, at: Snapshot) {
        if (patch.retired.isEmpty()) return
        if (sub.actor != ENGINE || sub.grant != ENGINE_GRANT) {
            throw Refusal(Witness(Clause.AUTHORITY, reason = "only the engine retires closed history"))
        }
        val overlap = updates.keys.firstOrNull { it in patch.retired }
        if (overlap != null) refuse(overlap, "$overlap cannot be written and retired in the same patch")
        at.requireRetirement(patch.retired, sub.now)
        for ((id, element) in updates) {
            val retired = element.references().firstOrNull { it in patch.retired }
            if (retired != null) refuse(retired, "$retired would still be referenced by $id")
        }
    }

    private fun unrewritten(updates: Map<WorkId, Element>, base: Snapshot) {
        for ((id, element) in updates) {
            val old = base[id] ?: continue
            if (old::class != element::class) refuse(id, "$id cannot change element type")
            if (old is Uses && element is Uses && (
                    old.disposition != null || element.disposition == null ||
                        old.copy(disposition = element.disposition) != element
                    )
            ) refuse(id, "a reservation permits exactly one immutable disposition")
            if ((old is Attests || old is Decides || old is Record) &&
                old != element
            ) {
                refuse(id, "$id is evidence or a decision and is never rewritten")
            }
        }
    }

    // A raw patch is any change a caller builds; only the module's verbs may create or change
    // commitments, evidence, decisions, grants and holds, so authority and evidence cannot be forged.
    private fun families(sub: Submission, patch: Patch, updates: Map<WorkId, Element>, base: Snapshot, view: View) {
        for ((id, element) in updates) {
            val old = base[id]
            if (element is Commits && (old as? Commits)?.terms != element.terms) {
                view.validateTerms(id, element.terms, updates)
            }
            if (!patch.allowsVerbal(id) &&
                (element.verbal || old.verbal)
            ) {
                refuse(id, "$id is ${(old ?: element).family} and changes only through its verbs")
            }
            if (element is Record && old == null && !view.represents(sub.actor, element.source, element.scope)) {
                throw Refusal(Witness(Clause.AUTHORITY, id, holder = element.source, reason = "${sub.actor} cannot record for ${element.source}"))
            }
            if (old is Proposition && sub.grant != ENGINE_GRANT && (
                    element !is Proposition || element.verifiers != old.verifiers ||
                        old.evidencePolicy != element.evidencePolicy ||
                        ((old.verifiers.isNotEmpty() || old.query.usesEvidence()) && old.query != element.query)
                    )
            ) {
                refuse(id, "only the engine changes the evidence policy of $id")
            }
            if (old is Resource && element is Resource && sub.grant != ENGINE_GRANT &&
                (old.capacity != element.capacity || old.scope != element.scope)
            ) refuse(id, "only the engine can resize or move a resource")
            if (element is Actor && sub.grant != ENGINE_GRANT) {
                val before = old as? Actor
                val declares = if (before == null) {
                    element.checker || element.factors.isNotEmpty()
                } else {
                    before.factors != element.factors || before.checker != element.checker ||
                        before.role != element.role || before.scope != element.scope
                }
                if (declares) refuse(id, "only the engine changes identity or credentials of $id")
            }
        }
    }

    private val Element?.verbal: Boolean get() = this?.family?.let { it in VERBAL } == true

    private fun validity(patch: Patch, base: Snapshot, candidate: Snapshot, view: View, now: Long) {
        for (check in checks) {
            val after = View(candidate, now, rules = rules)
            if (check.query.evaluate(after) != Truth.HOLDS) {
                throw Refusal(
                    Witness(
                        Clause.VALIDITY,
                        after.reads.predicates().firstOrNull {
                            it.id in patch.footprint
                        }?.id,
                        reason = "check ${check.name} fails"
                    )
                )
            }
            view.reads.addAll(after.reads)
        }
        for (law in laws) {
            val before = View(base, now, rules = rules)
            val after = View(candidate, now, rules = rules)
            val witness = law.admit(patch, before, after)
            view.reads.addAll(before.reads)
            view.reads.addAll(after.reads)
            if (witness != null) {
                throw Refusal(
                    if (witness.clause ==
                        Clause.VALIDITY
                    ) {
                        witness
                    } else {
                        witness.copy(clause = Clause.VALIDITY)
                    }
                )
            }
        }
    }

    private fun guard(
        sub: Submission,
        patch: Patch,
        touched: Set<Predicate>,
        base: Snapshot,
        candidate: Snapshot,
        view: View,
        publish: Boolean,
    ): Guarded {
        val budget = sub.budget ?: budget
        val affected = touched.flatMapTo(HashSet()) { base.guardsOf(it) } - patch.exempt - patch.retired
        val observed = HashMap<WorkId, Set<Predicate>>()
        val atRisk = HashMap<WorkId, Element>()
        val events = ArrayList<Event>()
        for (id in affected) {
            val previous = view.get<Commits>(id)
            val c = patch.writes[id] as? Commits ?: previous
            // Reporting or renewing a live obligation in a transaction does not waive its guards.
            if (previous.state !in LIVE || c.state !in LIVE || c.terms != previous.terms) continue
            val reads = PredicateSet()
            var complete = true
            for ((condition, expr) in c.terms.conditions()) {
                val before = base.evaluate(expr, sub.now, budget, rules)
                val after = candidate.evaluate(expr, sub.now, budget, rules)
                view.reads.addAll(before.reads)
                view.reads.addAll(after.reads)
                reads.addAll(after.reads)
                if (before.truth == null || after.truth == null) {
                    complete = false
                    if (c.terms.timeout == Timeout.FAIL_CLOSED) {
                        if (publish) waiting.update { it + sub }
                        throw Refusal(Witness(Clause.GUARD, condition, id, c.debtor, c.creditor, "$id needs asynchronous verification"))
                    }
                    atRisk[id] = c.copy(atRisk = true)
                    events += Event.AtRisk(id, c.debtor, c.creditor)
                } else if (before.truth == Truth.HOLDS && after.truth == Truth.FAILS && !patch.observation) {
                    val predicate = after.reads.predicates().firstOrNull { it.id in patch.footprint }
                    throw Refusal(Witness(Clause.GUARD, predicate?.id, id, c.debtor, c.creditor, "the change breaks $condition of $id"))
                }
            }
            if (complete) observed[id] = reads.toSet()
        }
        for ((id, element) in patch.writes) {
            if (element !is Commits || element.state !in LIVE) continue
            val reads = PredicateSet()
            for ((_, expr) in element.terms.conditions()) reads.addAll(candidate.evaluate(expr, sub.now, rules = rules).reads)
            view.reads.addAll(reads)
            observed[id] = reads.toSet()
        }
        return Guarded(affected, observed, atRisk, events)
    }

    private fun freshness(
        view: View,
        touched: Set<Predicate>,
        base: Snapshot,
        current: Snapshot,
        guarded: Guarded,
        created: Set<WorkId>,
        exempt: Set<WorkId>,
    ): Witness? {
        if (current.sequence == base.sequence) return null
        view.reads.predicates().firstOrNull { current.changedSince(base, it) }?.let {
            return Witness(Clause.FRESHNESS, it.id, reason = "$it was written after revision ${base.revision}")
        }
        val formed = touched.asSequence().flatMap { current.guardsOf(it) }
            .firstOrNull { it !in guarded.evaluated && it !in exempt && it !in created }
        return formed?.let {
            Witness(
                Clause.FRESHNESS, commitment = it,
                reason = "$it began guarding this region after revision ${base.revision}",
            )
        }
    }

    private fun authority(sub: Submission, patch: Patch, writes: Map<WorkId, Element>, at: Snapshot): Witness? {
        val grant =
            at[sub.grant] as? Grants
                ?: return Witness(Clause.AUTHORITY, sub.grant, reason = "${sub.grant} is not a grant")
        fun refused(
            reason: String,
            predicate: WorkId? = sub.grant,
        ) = Witness(Clause.AUTHORITY, predicate, holder = grant.grantor, reason = reason)
        if (grant.grantee != sub.actor) return refused("${sub.grant} belongs to ${grant.grantee}")
        val view = View(at, sub.now, rules = rules)
        val blocked = try {
            View(at, sub.now, budget, rules).blockedGrant(sub.grant)
        } catch (_: BudgetExceeded) {
            sub.grant
        }
        if (blocked != null) return refused("${sub.grant} is revoked, expired, or lacks a live credential", blocked)
        grant.review?.let { choice ->
            val decision = patch.writes.values.filterIsInstance<Decides>().singleOrNull()
            if (patch.verb != "decide" || !patch.byVerb || patch.commitment != choice || decision == null ||
                decision.choice != choice || decision.stance !in setOf(Stance.ADOPT, Stance.REJECT)
            ) {
                return refused("${sub.grant} decides only the review of $choice")
            }
        }
        val rights = effectiveRights(sub.grant, grant)
        if (patch.observation && patch.footprint.any { !patch.allowsVerbal(it) }) {
            return refused("observations cannot carry ordinary writes")
        }
        for (id in patch.footprint) {
            val existing = at[id]
            if (existing != null &&
                !at.within(existing.scope, grant.over)
            ) {
                return refused("$id lies outside ${grant.over}", id)
            }
            if (existing is Subject && existing.modality == Modality.OBSERVED && Right.ATTEST !in rights) {
                return refused("changing an observed fact requires ATTEST", id)
            }
            if (id in patch.retired) continue
            val element = writes[id] ?: existing ?: continue
            if (!withinWithPatch(element.scope, grant.over, writes, at)) return refused("$id lies outside ${grant.over}", id)
            if (existing is Scope && existing != element && sub.grant != ENGINE_GRANT) {
                return refused("only the engine changes scope administration", id)
            }
            if (element is Record && element.payload != null &&
                (sub.grant != ENGINE_GRANT || !at.validPrivateWrite(id, element, sub.actor, sub.now, writes.size))
            ) return refused("invalid private record", id)
            if (element is Record && !patch.allowsVerbal(id) && Right.WRITE !in rights) {
                return refused("raw records require WRITE", id)
            }
            if (element is Commits) {
                if (rights.none { it == Right.WRITE || it == Right.DECIDE || it == Right.ACCEPT }) {
                    return refused("a commitment requires write or decision authority", id)
                }
                val problem = view.leaseAuthority(existing as? Commits, element, writes)
                if (problem != null) return refused(problem, id)
            }
            val problem = writeAuthority(element, sub.grant, grant, view, writes)
            if (problem != null) return refused(problem, id)
        }
        return capacityRefusal(view, sub, writes, grant)
    }

    private fun writeAuthority(
        element: Element,
        source: WorkId,
        grant: Grants,
        view: View,
        writes: Map<WorkId, Element>,
    ): String? {
        if (element.writesWithRight &&
            Right.WRITE !in effectiveRights(source, grant)
        ) {
            return "the grant requires WRITE for ${element.kind ?: element.family}"
        }
        val rights = effectiveRights(source, grant)
        if (element is Subject && element.modality == Modality.OBSERVED &&
            source != ENGINE_GRANT && Right.ATTEST !in rights
        ) return "observed facts require ATTEST"
        if (element is Withdraws && Right.ATTEST !in rights) return "withdrawal requires ATTEST"
        if (element is Grants && element.revoked && source != ENGINE_GRANT && element.parent != source) {
            return "revocation requires the issuing authority"
        }
        if (element is Uses) {
            val resource = (writes[element.resource] ?: view.snapshot[element.resource]) as? Resource
            if (resource == null || !withinWithPatch(resource.scope, grant.over, writes, view.snapshot)) {
                return "a reservation reaches beyond the granted scope"
            }
        }
        if (element is Attests) {
            val target = (writes[element.proposition] ?: view.snapshot[element.proposition]) as? Proposition
            if (!view.eligibleToAttest(element.proposition, target, source, grant, element.verifier)) {
                return "the verifier is not eligible to attest"
            }
        }
        if (element is Contributes) {
            val allowed = listOf(element.part, element.whole).all { end ->
                val target = writes[end] ?: view.snapshot[end]
                target != null && withinWithPatch(target.scope, grant.over, writes, view.snapshot)
            }
            if (!allowed) return "a contribution reaches beyond the granted scope"
        }
        return null
    }

    private val Element.writesWithRight: Boolean get() = when (this) {
        is Subject, is Structural, is TransitionEdge, is Proposition,
        is Scope, is Resource, is Actor, is Contributes -> true

        else -> false
    }

    private fun withinWithPatch(scope: WorkId, ancestor: WorkId, writes: Map<WorkId, Element>, at: Snapshot): Boolean {
        var current: WorkId? = scope
        if (current == ancestor) return true
        val visited = HashSet<WorkId>()
        while (current != null && visited.add(current)) {
            if (current == ancestor) return true
            current = ((writes[current] ?: at[current]) as? Scope)?.parent
        }
        return false
    }

    private fun lease(sub: Submission, patch: Patch, at: Snapshot): Witness? {
        val view = View(at, sub.now, rules = rules)
        for (id in patch.footprint) {
            val holder = at.leaseHolder(id) ?: continue
            if (holder in patch.exempt) continue
            val c = at[holder] as? Commits ?: continue
            val allowed = view.canExercise(c, sub.actor) ||
                c.delegates.any { child ->
                    val delegated = at[child] as? Commits
                    delegated != null && delegated.parent == holder && delegated.state == State.ACTIVE &&
                        id in delegated.terms.lease && view.grantLive(c.authority) &&
                        view.canExercise(delegated, sub.actor)
                } ||
                (id in patch.merges && id !in patch.writes && c.terms.merge == MergeLaw.COMMUTATIVE) ||
                patch.permissions.any { view.permitted(it, holder, c, sub.actor) }
            if (!allowed) return Witness(Clause.LEASE, id, holder, c.debtor, c.creditor, "$id is leased to ${c.debtor} under $holder")
        }
        return leaseClaims(patch, at)
    }

    private fun leaseClaims(patch: Patch, at: Snapshot): Witness? {
        val claimed = HashMap<WorkId, WorkId>()
        for ((id, element) in patch.writes) {
            if (element !is Commits || !element.holdsLease) continue
            for (predicate in element.terms.lease) {
                val other = claimed.put(predicate, id) ?: retainedLease(predicate, patch, at) ?: continue
                if (other == id) continue
                val holder = (patch.writes[other] ?: at[other]) as? Commits
                return Witness(Clause.LEASE, predicate, other, holder?.debtor, holder?.creditor, "$predicate is already leased under $other")
            }
        }
        return null
    }

    private fun retainedLease(predicate: WorkId, patch: Patch, at: Snapshot): WorkId? {
        val holder = at.leaseHolder(predicate) ?: return null
        val updated = patch.writes[holder] as? Commits ?: return holder.takeUnless { it in patch.retired }
        return holder.takeIf { updated.holdsLease && predicate in updated.terms.lease }
    }

    companion object {
        internal val VERBAL =
            setOf(Family.COMMITS, Family.ATTESTS, Family.DECIDES, Family.GRANTS, Family.USES, Family.WITHDRAWS)

        val ENGINE = WorkId(1)
        val ENGINE_GRANT = WorkId(2)

        fun genesis(): Snapshot = Snapshot.EMPTY.next(
            Patch(
                "genesis",
                mapOf(
                    ROOT to Scope("root", null),
                    ENGINE to Actor("engine", ActorRole.SERVICE, ROOT),
                    // Keep historical genesis roots stable. The engine uses effectiveRights for new rights.
                    ENGINE_GRANT to Grants(ENGINE, ENGINE, Right.entries.toSet() - Right.READ, ROOT),
                ),
            ),
            0,
            ENGINE,
            0,
        )

        fun replay(
            entries: Iterable<JournalEntry>,
            from: Snapshot = genesis(),
            hasher: Hasher = Hasher.SHA256,
            laws: List<Law> = emptyList(),
            rules: Rules = Rules.NONE,
            allowLegacyUnsigned: Boolean = false,
        ): Snapshot = replayVerified(entries, from, hasher, allowLegacyUnsigned) { previous, entry, next ->
            if (laws.isNotEmpty()) {
                val row = entry.transition
                val writes = entry.writes.associate { it.id to it.element }
                val patch = Patch(row.verb, writes, commitment = row.commitment, cites = row.cites)
                    .removing(entry.retired.toSet()).renewing(entry.renewed.toSet())
                for (law in laws) {
                    law.admit(patch, View(previous, row.at, rules = rules), View(next, row.at, rules = rules))
                        ?.let { throw Refusal(it) }
                }
            }
        }
    }
}
