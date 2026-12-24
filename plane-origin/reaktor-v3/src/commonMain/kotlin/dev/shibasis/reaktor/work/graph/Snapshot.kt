@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.index.ElementIndex
import dev.shibasis.reaktor.work.graph.spine.IntervalHold
import dev.shibasis.reaktor.work.graph.spine.V3Spine
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.collections.immutable.toPersistentHashSet
import kotlinx.collections.immutable.toPersistentList
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.reflect.KClass

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Transition")
data class Transition(
    val revision: Long,
    val verb: String,
    val actor: WorkId,
    val commitment: WorkId?,
    val cites: List<WorkId>,
    val at: Long,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val publication: Long? = null,
)

class Patch(
    val verb: String,
    val writes: Map<WorkId, Element> = emptyMap(),
    val merges: Map<WorkId, (Element) -> Element> = emptyMap(),
    val commitment: WorkId? = null,
    val cites: List<WorkId> = emptyList(),
    val exempt: Set<WorkId> = emptySet(),
    val permissions: Set<WorkId> = emptySet(),
    val observation: Boolean = false,
) {
    internal var byVerb = false
        private set

    internal var verbWrites: Set<WorkId> = emptySet()
        private set

    internal var retired: Set<WorkId> = emptySet()
        private set

    internal var renewed: Set<WorkId> = emptySet()
        private set

    val footprint: Set<WorkId> get() = writes.keys + merges.keys + retired

    internal fun removing(ids: Set<WorkId>): Patch = also { retired = ids.toSet() }

    internal fun renewing(ids: Set<WorkId>): Patch = also { renewed = ids.toSet() }

    internal fun asVerb(): Patch = also { byVerb = true }

    internal fun withVerbWrites(ids: Set<WorkId>): Patch = also { verbWrites = ids }

    internal fun allowsVerbal(id: WorkId): Boolean = byVerb || id in verbWrites

    internal val trusted: Boolean get() = byVerb || verbWrites.isNotEmpty()

    fun with(extra: Map<WorkId, Element>) =
        Patch(verb, writes + extra, merges, commitment, cites, exempt, permissions, observation).also {
            it.byVerb = false
            it.verbWrites = verbWrites + if (byVerb) writes.keys else emptySet()
            it.retired = retired
            it.renewed = renewed
        }
}

class Snapshot private constructor(
    val revision: Long,
    @InternalV3Api
    val sequence: Long,
    private val elements: Column<Element>,
    private val created: Column<Long>,
    private val written: Column<Long>,
    private val leases: Column<WorkId>,
    private val guards: Column<Set<WorkId>>,
    private val observed: Column<Set<Predicate>>,
    private val holds: Column<List<WorkId>>,
    private val delegations: Column<List<WorkId>>,
    private val incidence: Column<List<WorkId>>,
    private val keys: Column<Long>,
    private val history: Column<Transition>,
    private val references: Column<Set<WorkId>>,
    private val activity: Column<Long>,
    private val revoked: Column<Long>,
    private val progress: Column<CommitmentHistory>,
    private val highWater: Int,
    private val creators: Column<WorkId> = Column(),
    private val index: ElementIndex = ElementIndex(),
    val journalDigest: String? = null,
) {
    internal val medians by lazy { durationMedians() }

    operator fun get(id: WorkId): Element? = elements[id.slot]
    fun createdAt(id: WorkId): Long? = created[id.slot]
    fun createdBy(id: WorkId): WorkId? = creators[id.slot]
    /** Duplicate names resolve to the same lowest slot as ordered enumeration, including after replay. */
    fun childScope(parent: WorkId, name: String): WorkId? = index.scopes(parent, name).minByOrNull { it.slot }

    fun address(address: String): WorkId? = index.address(address).minByOrNull { it.slot }
    fun subjectsAt(address: String): Sequence<Pair<WorkId, Subject>> = subjects(index.address(address))
    fun subjectsIn(scheme: String): Sequence<Pair<WorkId, Subject>> = subjects(index.scheme(scheme))
    fun relations(family: Family): Sequence<Pair<WorkId, Element>> = members(index.family(family))

    @PublishedApi
    internal fun members(type: KClass<out Element>): Sequence<Pair<WorkId, Element>> =
        if (type == Element::class) elements() else members(index.ids(type))

    private fun members(ids: Set<WorkId>) = ids.asSequence().sortedBy { it.slot }.map { it to requireNotNull(get(it)) }
    private fun subjects(ids: Set<WorkId>) = members(ids).map { (id, element) -> id to element as Subject }
    fun lastWrite(predicate: Predicate): Long = written[predicate.index] ?: 0L
    fun leaseHolder(id: WorkId): WorkId? = leases[id.slot]
    fun guardsOf(predicate: Predicate): Set<WorkId> = guards[predicate.index].orEmpty()
    fun observedBy(commitment: WorkId): Set<Predicate> = observed[commitment.slot].orEmpty()
    fun holdsOn(resource: WorkId): List<WorkId> = holds[resource.slot].orEmpty()
    fun delegationsOf(principal: WorkId): List<WorkId> = delegations[principal.slot].orEmpty()
    fun incident(id: WorkId): List<WorkId> = incidence[id.slot].orEmpty()
    fun admitted(key: WorkId): Long? = keys[key.slot]
    fun elements(): Sequence<Pair<WorkId, Element>> = elements.entries().map { (slot, element) ->
        WorkId(slot) to
            element
    }
    fun transitions(): Sequence<Transition> =
        (maxOf(0, sequence - HistoryLimit + 1)..sequence).asSequence().mapNotNull(::transition)

    fun transition(revision: Long): Transition? = history[historyIndex(revision)]?.takeIf { it.revision == revision }

    @InternalV3Api
    fun highestSlot(): Int = highWater
    internal fun referencesTo(id: WorkId): Set<WorkId> = references[id.slot].orEmpty()
    internal fun lastActivity(id: WorkId): Long? = activity[id.slot]
    internal fun revokedAt(id: WorkId): Long? = revoked[id.slot]
    internal fun commitmentHistory(id: WorkId): CommitmentHistory = progress[id.slot] ?: CommitmentHistory()

    internal fun changedSince(base: Snapshot, predicate: Predicate): Boolean =
        lastWrite(predicate) > base.sequence || base[predicate.id] != null && this[predicate.id] == null

    inline fun <reified T : Element> all(): Sequence<Pair<WorkId, T>> =
        members(T::class).mapNotNull { (id, element) -> (element as? T)?.let { id to it } }

    fun resolve(patch: Patch): Map<WorkId, Element> {
        if (patch.merges.isEmpty()) return patch.writes
        val updates = LinkedHashMap(patch.writes)
        for ((id, merge) in patch.merges) {
            updates[id] =
                merge(updates[id] ?: get(id) ?: refuse(id, "nothing to merge into"))
        }
        return updates
    }

    fun touched(updates: Map<WorkId, Element>, retired: Set<WorkId> = emptySet()): Set<Predicate> = buildSet {
        for ((id, element) in updates) {
            add(id.predicate)
            val old = get(id)?.ends()?.toSet().orEmpty()
            val new = element.ends().toSet()
            for (end in (old - new) + (new - old)) if (end != id) add(end.dependents)
        }
        for (id in retired) {
            add(id.predicate)
            add(id.dependents)
            for (end in get(id)?.ends().orEmpty()) if (end != id) add(end.dependents)
        }
    }

    internal fun next(
        patch: Patch,
        revision: Long,
        actor: WorkId,
        now: Long,
        observedNow: Map<WorkId, Set<Predicate>> = emptyMap(),
        key: WorkId? = null,
    ): Snapshot = apply(
        resolve(patch), Transition(revision, patch.verb, actor, patch.commitment, patch.cites, now),
        observedNow, key, patch.retired, patch.renewed
    )

    @InternalV3Api
    fun apply(entry: JournalEntry): Snapshot =
        apply(
            entry.writes.associate { it.id to it.element }, entry.transition,
            entry.observed.associate {
                it.commitment to it.predicates.toSet()
            },
            entry.key, entry.retired.toSet(), entry.renewals()
        ).chained(entry.digest)

    internal fun apply(
        updates: Map<WorkId, Element>,
        transition: Transition,
        observedNow: Map<WorkId, Set<Predicate>>,
        key: WorkId?,
        retired: Set<WorkId> = emptySet(),
        renewed: Set<WorkId> = emptySet(),
        touched: Set<Predicate> = touched(updates, retired),
    ): Snapshot {
        val revision = transition.revision
        val publication = transition.publication ?: revision
        val changed = updates.keys + retired
        val leaseUpdates = HashMap<Int, WorkId?>()
        for (id in changed) {
            val old = get(id) as? Commits ?: continue
            if (old.holdsLease) for (p in old.terms.lease) if (leases[p.slot] == id) leaseUpdates[p.slot] = null
        }
        for ((id, new) in updates) {
            if (new is Commits &&
                new.holdsLease
            ) {
                for (p in new.terms.lease) leaseUpdates[p.slot] = id
            }
        }

        val regions = HashMap<Int, PersistentSet<WorkId>>()
        val observedUpdates = HashMap<Int, Set<Predicate>?>()
        for (id in changed.filter { updates[it] is Commits || get(it) is Commits } + observedNow.keys) {
            val old = get(id) as? Commits
            val new = if (id in retired) null else (updates[id] ?: get(id)) as? Commits
            val oldRegion = if (old != null &&
                old.state in LIVE
            ) {
                old.terms.lease.mapTo(HashSet()) { it.predicate } + observedBy(id)
            } else {
                emptySet()
            }
            val newObserved = if (new != null && new.state in LIVE) observedNow[id] ?: observedBy(id) else emptySet()
            val newRegion = if (new != null &&
                new.state in LIVE
            ) {
                new.terms.lease.mapTo(HashSet()) { it.predicate } + newObserved
            } else {
                emptySet()
            }
            observedUpdates[id.slot] = newObserved.ifEmpty { null }
            for (p in oldRegion - newRegion) {
                regions[p.index] =
                    (regions[p.index] ?: guardsOf(p).toPersistentHashSet()).remove(id)
            }
            for (p in newRegion - oldRegion) {
                regions[p.index] =
                    (regions[p.index] ?: guardsOf(p).toPersistentHashSet()).add(id)
            }
        }

        val writtenUpdates = touched.associate { it.index to revision.takeUnless { _ -> it.id in retired } }
        val createdUpdates = changed.filter { it in retired || get(it) == null }
            .associate { it.slot to revision.takeUnless { _ -> it in retired } }
        val holdUpdates = LinkedHashMap<Int, PersistentList<WorkId>>()
        val delegationUpdates = LinkedHashMap<Int, PersistentList<WorkId>>()
        val incidenceUpdates = LinkedHashMap<Int, PersistentList<WorkId>>()
        val referenceUpdates = LinkedHashMap<Int, PersistentSet<WorkId>>()
        val activeUpdates = HashMap<Int, Long?>()
        val revokedUpdates = HashMap<Int, Long?>()

        for (id in changed) {
            val old = get(id)
            val new = updates[id]
            val oldHold = (old as? Uses)?.resource
            val newHold = (new as? Uses)?.resource
            if (oldHold != newHold) {
                oldHold?.let {
                    holdUpdates[it.slot] =
                        (holdUpdates[it.slot] ?: holdsOn(it).toPersistentList()).remove(id)
                }
                newHold?.let { holdUpdates[it.slot] = (holdUpdates[it.slot] ?: holdsOn(it).toPersistentList()).add(id) }
            }
            val oldGrant = (old as? Grants)?.takeIf { Right.ACT_FOR in it.rights }?.grantor
            val newGrant = (new as? Grants)?.takeIf { Right.ACT_FOR in it.rights }?.grantor
            if (oldGrant != newGrant) {
                oldGrant?.let {
                    delegationUpdates[it.slot] =
                        (delegationUpdates[it.slot] ?: delegationsOf(it).toPersistentList()).remove(id)
                }
                newGrant?.let {
                    delegationUpdates[it.slot] =
                        (delegationUpdates[it.slot] ?: delegationsOf(it).toPersistentList()).add(id)
                }
            }
            val oldEnds = old?.ends()?.toSet().orEmpty() - id
            val newEnds = new?.ends()?.toSet().orEmpty() - id
            for (end in oldEnds - newEnds) {
                incidenceUpdates[end.slot] =
                    (incidenceUpdates[end.slot] ?: incident(end).toPersistentList()).remove(id)
            }
            for (end in newEnds - oldEnds) {
                incidenceUpdates[end.slot] =
                    (incidenceUpdates[end.slot] ?: incident(end).toPersistentList()).add(id)
            }
            val oldRefs = old?.references().orEmpty() - id
            val newRefs = new?.references().orEmpty() - id
            for (end in oldRefs - newRefs) {
                if (end.retires) {
                    referenceUpdates[end.slot] =
                        (referenceUpdates[end.slot] ?: referencesTo(end).toPersistentHashSet()).remove(id)
                }
            }
            for (end in newRefs - oldRefs) {
                if (end.retires) {
                    referenceUpdates[end.slot] =
                        (referenceUpdates[end.slot] ?: referencesTo(end).toPersistentHashSet()).add(id)
                }
            }
            if (new is Commits && new.state == State.ACTIVE &&
                (old !is Commits || old.state != State.ACTIVE || old.inReview && !new.inReview || old.debtor != new.debtor)
            ) {
                activeUpdates[id.slot] = transition.at
            } else if (old is Commits && (new as? Commits)?.state != State.ACTIVE) {
                activeUpdates[id.slot] = null
            }
            if (new is Grants && new.revoked &&
                (old as? Grants)?.revoked != true
            ) {
                revokedUpdates[id.slot] = transition.at
            }
            if (old is Grants && (new as? Grants)?.revoked != true) revokedUpdates[id.slot] = null
        }
        for (id in renewed) {
            if (id !in retired &&
                ((updates[id] ?: get(id)) as? Commits)?.state == State.ACTIVE
            ) {
                activeUpdates[id.slot] = transition.at
            }
        }
        val progressUpdates = transition.commitment?.takeIf {
            it !in retired && (updates[it] ?: get(it)) is Commits
        }?.let { id ->
            val prior = commitmentHistory(id)
            val next = prior.after(transition)
            if (next === prior) emptyMap() else mapOf(id.slot to next)
        }.orEmpty()
        val removed = retired.associate { it.slot to null }
        val removedPredicates = retired.flatMap {
            listOf(it.predicate.index, it.dependents.index)
        }.associateWith { null }
        return Snapshot(
            publication,
            revision,
            elements.with(updates.mapKeys { it.key.slot } + removed),
            created.with(createdUpdates),
            written.with(writtenUpdates + removedPredicates),
            leases.with(leaseUpdates + removed),
            guards.with(regions.mapValues { (_, set) -> set.ifEmpty { null } } + removedPredicates),
            observed.with(observedUpdates + removed),
            holds.with(holdUpdates.mapValues { it.value.ifEmpty { null } } + removed),
            delegations.with(delegationUpdates.mapValues { it.value.ifEmpty { null } } + removed),
            incidence.with(incidenceUpdates.mapValues { it.value.ifEmpty { null } } + removed),
            keys.with(listOfNotNull(key?.let { it.slot to publication }).toMap() + removed),
            history.with(mapOf(historyIndex(revision) to transition)),
            references.with(referenceUpdates.mapValues { it.value.ifEmpty { null } } + removed),
            activity.with(activeUpdates + removed),
            revoked.with(revokedUpdates + removed),
            progress.with(progressUpdates + removed),
            maxOf(highWater, updates.keys.maxOfOrNull { it.slot } ?: 0, key?.slot ?: 0),
            creators.with(createdUpdates.mapValues { (_, revision) -> revision?.let { transition.actor } }),
            changed.fold(index) { next, id -> next.replace(id, get(id), updates[id]) },
            journalDigest,
        )
    }

    internal fun chained(digest: String?): Snapshot = Snapshot(
        revision, sequence, elements, created, written, leases, guards, observed, holds, delegations, incidence,
        keys, history, references, activity, revoked, progress, highWater, creators, index, digest,
    )

    fun image(): SnapshotImage = SnapshotImage(
        revision = revision,
        sequence = sequence,
        elements = elements.entries().map { (slot, element) -> Write(WorkId(slot), element) }.toList(),
        created = created.cells(),
        written = written.cells(),
        leases = leases.cells(),
        guards = guards.entries().map { (index, set) -> Cell(index, set.sortedBy { it.slot }) }.toList(),
        observed = observed.entries().map { (index, set) -> Cell(index, set.sortedBy { it.index }) }.toList(),
        holds = holds.cells(),
        delegations = delegations.cells(),
        incidence = incidence.cells(),
        keys = keys.cells(),
        history = transitions().toList(),
        highWater = highWater,
        activity = activity.cells(),
        revoked = revoked.cells(),
        progress = progress.cells(),
        creators = creators.cells(),
        journalDigest = journalDigest,
    )

    companion object {
        private const val HistoryLimit = 4096

        private fun historyIndex(revision: Long) = (revision % HistoryLimit).toInt()

        private val WorkId.retires: Boolean get() = this != ROOT && this != Store.ENGINE && this != Store.ENGINE_GRANT

        val EMPTY = Snapshot(
            0, 0, Column(), Column(), Column(), Column(), Column(), Column(), Column(), Column(),
            Column(), Column(), Column(), Column(), Column(), Column(), Column(), 0
        )

        private fun <T : Any> Column<T>.cells(): List<Cell<T>> = entries().map { (index, value) ->
            Cell(index, value)
        }.toList()

        private fun <T : Any> column(cells: List<Cell<T>>): Column<T> = Column<T>().with(
            cells.associate {
                it.index to
                    it.value
            }
        )

        fun of(image: SnapshotImage): Snapshot = Snapshot(
            image.revision,
            image.sequence,
            Column<Element>().with(image.elements.associate { it.id.slot to it.element }),
            column(image.created),
            column(image.written),
            column(image.leases),
            Column<Set<WorkId>>().with(image.guards.associate { it.index to it.value.toPersistentHashSet() }),
            Column<Set<Predicate>>().with(image.observed.associate { it.index to it.value.toPersistentHashSet() }),
            adjacencyColumn(image.holds),
            adjacencyColumn(image.delegations),
            adjacencyColumn(image.incidence),
            column(image.keys),
            Column<Transition>().with(image.history.takeLast(HistoryLimit).associateBy { historyIndex(it.revision) }),
            referenceColumn(image),
            activityColumn(image),
            revokedColumn(image),
            progressColumn(image),
            image.highWater
                ?: maxOf(image.elements.maxOfOrNull { it.id.slot } ?: 0, image.keys.maxOfOrNull { it.index } ?: 0),
            creatorColumn(image),
            image.elements.fold(ElementIndex()) { next, write -> next.replace(write.id, null, write.element) },
            image.journalDigest,
        )

        private fun adjacencyColumn(cells: List<Cell<List<WorkId>>>): Column<List<WorkId>> =
            Column<List<WorkId>>().with(cells.associate { it.index to it.value.toPersistentList() })

        private fun referenceColumn(image: SnapshotImage): Column<Set<WorkId>> {
            val references = HashMap<Int, PersistentSet<WorkId>>()
            for ((id, element) in image.elements) {
                for (target in element.references()) {
                    if (target != id && target.retires) {
                        references[target.slot] = (references[target.slot] ?: persistentHashSetOf()).add(id)
                    }
                }
            }
            return Column<Set<WorkId>>().with(references)
        }

        private fun activityColumn(image: SnapshotImage): Column<Long> {
            image.activity?.let { return column(it) }
            val last = image.history.asSequence().filter { it.verb in legacyRenewals }
                .mapNotNull { transition -> transition.commitment?.let { it.slot to transition.at } }.toMap()
            val activity = image.elements.mapNotNull { (id, element) ->
                last[id.slot]?.takeIf { element is Commits && element.state == State.ACTIVE }?.let { Cell(id.slot, it) }
            }
            return column(activity)
        }

        private fun revokedColumn(image: SnapshotImage): Column<Long> {
            image.revoked?.let { return column(it) }
            val history = image.history.associateBy { it.revision }
            val written = image.written.associate { it.index to it.value }
            val revoked = image.elements.mapNotNull { (id, element) ->
                if (element is Grants && element.revoked) {
                    history[written[id.predicate.index]]?.at?.let { Cell(id.slot, it) }
                } else {
                    null
                }
            }
            return column(revoked)
        }

        private fun progressColumn(image: SnapshotImage): Column<CommitmentHistory> {
            image.progress?.let { return column(it) }
            val commitments = image.elements.filter { it.element is Commits }.mapTo(HashSet()) { it.id }
            val facts = LinkedHashMap<Int, CommitmentHistory>()
            for (transition in image.history) {
                val id = transition.commitment?.takeIf { it in commitments } ?: continue
                val previous = facts[id.slot] ?: CommitmentHistory()
                val next = previous.after(transition)
                if (next !== previous) facts[id.slot] = next
            }
            return column(facts.map { (slot, history) -> Cell(slot, history) })
        }

        private fun creatorColumn(image: SnapshotImage): Column<WorkId> {
            image.creators?.let { return column(it) }
            val history = image.history.associateBy { it.revision }
            return column(image.created.mapNotNull { cell -> history[cell.value]?.let { Cell(cell.index, it.actor) } })
        }
    }
}

internal fun Uses.held(state: State?, now: Long): Boolean =
    disposition == null && (escrow != null || now < until && (state == null || state in OPEN || state == State.VIOLATED))

internal fun Uses.charged(state: State?): Long {
    disposition?.let { return it.allocation.debit }
    return if (escrow == null && state in WITHDRAWN) 0 else amount
}

fun Snapshot.liveHolds(resource: WorkId, now: Long): List<Uses> =
    holdsOn(resource).mapNotNull { get(it) as? Uses }.filter { use ->
        use.held((get(use.commitment) as? Commits)?.state, now)
    }

/** Half-open intervals release capacity before a simultaneous acquisition. */
fun peakLoad(holds: List<Uses>, from: Long, until: Long): Long =
    sweep(holds, from, until, Long.MAX_VALUE).peakLoad

internal fun exceedsCapacity(holds: List<Uses>, from: Long, until: Long, capacity: Long): Boolean =
    sweep(holds, from, until, capacity).exceeded

private fun sweep(holds: List<Uses>, from: Long, until: Long, capacity: Long) =
    V3Spine.select().sweepPeakLoad(holds.map { IntervalHold(it.amount, it.from, it.until) }, from, until, capacity)

private inline fun Snapshot.units(resource: WorkId, amount: (Uses) -> Long): Long {
    var total = 0L
    for (id in holdsOn(resource)) {
        val use = get(id) as? Uses ?: continue
        total += minOf(Long.MAX_VALUE - total, amount(use).coerceAtLeast(0L))
    }
    return total
}

/** A paid or consumed unit can never re-enter the reservable pool. */
fun Snapshot.available(resource: WorkId, from: Long, until: Long, now: Long): Long {
    val capacity = (get(resource) as? Resource)?.capacity ?: return 0
    val debited = units(resource) { it.disposition?.allocation?.debit ?: 0 }
    val remaining = (capacity - debited).coerceAtLeast(0)
    return (remaining - peakLoad(liveHolds(resource, now), from, until)).coerceAtLeast(0)
}

fun Snapshot.spent(grant: WorkId, resource: WorkId): Long = units(resource) { use ->
    if (use.authority == grant) use.charged((get(use.commitment) as? Commits)?.state) else 0
}

fun Snapshot.received(recipient: WorkId, resource: WorkId): Long = units(resource) { use ->
    use.disposition?.allocation?.takeIf { it.recipient == recipient }?.transferred ?: 0
}

fun Snapshot.consumed(resource: WorkId): Long = units(resource) { it.disposition?.allocation?.consumed ?: 0 }

fun Snapshot.within(scope: WorkId, ancestor: WorkId): Boolean {
    if (scope == ancestor) return true
    var current: WorkId? = scope
    val visited = HashSet<WorkId>()
    while (current != null && visited.add(current)) {
        if (current == ancestor) return true
        current = (get(current) as? Scope)?.parent
    }
    return false
}
