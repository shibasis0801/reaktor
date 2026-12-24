@file:OptIn(ExperimentalAtomicApi::class, InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.hash.seal
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

class SubjectSpace(val name: String, val vocabulary: Vocabulary, val checks: List<Check> = emptyList(), val rules: Rules = Rules.NONE)

fun Party.precondition(proposition: WorkId, now: Long): Pair<WorkId, Outcome> {
    val (id, proposed) = propose(Terms(debtor = actor, creditor = actor, consequent = proposition, temporal = Temporal.MAINTAIN), now)
    return id to if (proposed is Outcome.Admitted) commit(id, now) else proposed
}

enum class Disagreement { FALSE_REFUSAL, MISSED_CONFLICT }

class Migrated(val store: Store, val exposed: List<Coupling>, val entries: List<JournalEntry> = emptyList())

class Migration(private val resolution: Map<WorkId, Set<WorkId>>) {
    val disagreements = mutableListOf<Pair<Disagreement, Witness>>()

    fun resolve(region: Set<WorkId>): Set<WorkId> = region.flatMapTo(LinkedHashSet()) { resolution[it] ?: setOf(it) }

    fun migrate(from: Snapshot, finer: Map<WorkId, Element>, checks: List<Check>, now: Long, rules: Rules = Rules.NONE): Migrated {
        val at = maxOf(now, from.transition(from.sequence)?.at ?: 0L)
        val changed = from.all<Commits>().mapNotNull { (id, work) ->
            val lease = resolve(work.terms.lease)
            if (lease == work.terms.lease) null else id to work.copy(terms = work.terms.copy(lease = lease))
        }.toMap()
        for ((id, value) in finer) {
            val old = from[id]
            require(value is Subject || value is Proposition) { "Migration may refine only subjects and propositions" }
            require(old == null || old::class == value::class) { "Migration changed the type of $id" }
        }
        val invalidated = resolution.filter { (id, targets) -> targets != setOf(id) }.keys.associateWith { id ->
            requireNotNull(from[id] as? Subject) { "Missing subject $id" }
        }
        val moved = from.migrationEntry("migrate", invalidated + changed + finer, at)
        val next = from.apply(moved)
        val observed = next.all<Commits>().filter { it.second.state in LIVE }.map { (id, work) ->
            val predicates = work.terms.conditions().flatMapTo(HashSet()) { (_, expr) ->
                next.evaluate(expr, at, rules = rules).reads.toSet()
            }
            Observed(id, predicates.toList())
        }.toList()
        val entries = listOf(moved, next.migrationEntry("recompute regions", emptyMap(), at, observed))
        val indexed = Store.replay(entries, from)
        val before = from.couplings().toSet()
        val store = Store(checks, initial = indexed, rules = rules)
        return Migrated(store, indexed.couplings().filter { it !in before }, entries)
    }

    private fun Snapshot.migrationEntry(
        verb: String,
        changes: Map<WorkId, Element>,
        now: Long,
        observed: List<Observed> = emptyList(),
    ): JournalEntry {
        val transition = Transition(sequence + 1, verb, Store.ENGINE, null, emptyList(), now, revision + 1)
        return JournalEntry(transition, changes.map { Write(it.key, it.value) }, observed).seal(journalDigest)
    }

    fun shadow(old: Store, new: Store, coarse: Submission, fine: Submission): Outcome {
        val authoritative = old.submit(coarse)
        val trial = new.trial(fine)
        when {
            authoritative is Outcome.Refused && trial is Outcome.Admitted ->
                disagreements +=
                    Disagreement.FALSE_REFUSAL to authoritative.witness

            authoritative is Outcome.Admitted && trial is Outcome.Refused ->
                disagreements +=
                    Disagreement.MISSED_CONFLICT to trial.witness

            authoritative is Outcome.Admitted -> new.submit(fine)
        }
        return authoritative
    }
}

data class SubjectAddress(val scheme: String, val path: String) {
    override fun toString() = "$scheme:$path"

    companion object {
        fun parse(text: String): SubjectAddress {
            val colon = text.indexOf(':')
            require(colon > 0) { "$text has no scheme" }
            return SubjectAddress(text.substring(0, colon), text.substring(colon + 1))
        }
    }
}

interface SubjectSpaceAdapter {
    val scheme: String
    val vocabulary: Vocabulary

    fun level(address: SubjectAddress): String

    fun kind(address: SubjectAddress): Kind = Kind.STATE

    fun extent(address: SubjectAddress): JsonElement?
}

data class DeclarationExtent(val file: String, val symbol: String, val firstLine: Int, val lastLine: Int) {
    init {
        require(file.isNotBlank() && symbol.isNotBlank())
        require(firstLine >= 0 && lastLine >= firstLine)
    }
}

class DeclarationSubjects(
    override val scheme: String,
    declarations: Collection<DeclarationExtent>,
) : SubjectSpaceAdapter {
    override val vocabulary = Vocabulary("code", listOf("Intent", "File", "Declaration"))
    private val byFile = declarations.distinct().groupBy(DeclarationExtent::file)
    private val byAddress = declarations.associateBy { address(it).path }

    init {
        require(byAddress.size == declarations.distinct().size) { "A declaration must have one extent per file" }
    }

    fun address(declaration: DeclarationExtent): SubjectAddress =
        SubjectAddress(scheme, "declaration:${declaration.file.length}:${declaration.file}:${declaration.symbol}")

    fun file(file: String): SubjectAddress = SubjectAddress(scheme, "file:$file")

    fun region(file: String, lines: IntRange? = null): Set<SubjectAddress> {
        require(lines == null || (!lines.isEmpty() && lines.first >= 0))
        val declarations = byFile[file].orEmpty()
        if (declarations.isEmpty()) return setOf(file(file))
        val matched = declarations.filter { span ->
            lines == null ||
                (span.firstLine <= lines.last && span.lastLine >= lines.first)
        }
        val regions = matched.filter { span ->
            if (lines == null) {
                true
            } else {
                val inside = maxOf(lines.first, span.firstLine)..minOf(lines.last, span.lastLine)
                val children = matched.filter { child ->
                    child.firstLine >= span.firstLine && child.lastLine <= span.lastLine &&
                        (child.firstLine > span.firstLine || child.lastLine < span.lastLine)
                }
                !covered(inside, children)
            }
        }.mapTo(LinkedHashSet(), ::address)
        if (lines == null || !covered(lines, matched)) regions.add(file(file))
        return regions
    }

    private fun covered(lines: IntRange, matching: List<DeclarationExtent>): Boolean {
        var uncovered = lines.first.toLong()
        for (span in matching.sortedBy(DeclarationExtent::firstLine)) {
            if (span.firstLine > uncovered) return false
            uncovered = maxOf(uncovered, span.lastLine.toLong() + 1)
            if (uncovered > lines.last) return true
        }
        return false
    }

    override fun level(address: SubjectAddress): String =
        if (address.path in byAddress) "Declaration" else "File"

    override fun extent(address: SubjectAddress): JsonElement? = byAddress[address.path]?.let { span ->
        buildJsonObject {
            put("file", span.file)
            put("symbol", span.symbol)
            put("firstLine", span.firstLine)
            put("lastLine", span.lastLine)
        }
    }
}

class SubjectSpaces(adapters: List<SubjectSpaceAdapter>) {
    private val adapters = adapters.associateBy { it.scheme }
    private val pending = AtomicReference(emptyMap<Pair<Store, String>, WorkId>())
    val schemes: Set<String> get() = adapters.keys

    init {
        require(this.adapters.size == adapters.size && adapters.all { it.scheme.isNotBlank() && ':' !in it.scheme }) {
            "Register one adapter per valid scheme"
        }
    }

    fun adapter(address: SubjectAddress): SubjectSpaceAdapter =
        adapters[address.scheme] ?: refuse(null, "no subject space serves ${address.scheme}:")

    fun find(snapshot: Snapshot, address: SubjectAddress): WorkId? = snapshot.address(address.toString())

    fun track(party: Party, address: SubjectAddress, scope: WorkId, now: Long): Pair<WorkId, Outcome> {
        val store = party.graph.store
        val adapter = adapter(address)
        val existing = store.snapshot()
        find(existing, address)?.let { return it to Outcome.Admitted(existing.revision) }
        val key = store to address.toString()
        val id = store.allocate()
        while (true) {
            val claimed = pending.load()
            claimed[key]?.let { other ->
                val admitted = store.snapshot().admitted(other)
                return other to
                    (
                        admitted?.let(Outcome::Admitted)
                            ?: Outcome.Refused(Witness(Clause.FRESHNESS, other, reason = "$other is being created"))
                        )
            }
            if (pending.compareAndSet(claimed, claimed + (key to id))) break
        }
        try {
            val fresh = store.snapshot()
            find(fresh, address)?.let { return it to Outcome.Admitted(fresh.revision) }
            val subject =
                Subject(
                    adapter.kind(address), key.second, adapter.vocabulary, adapter.level(address),
                    adapter.extent(address), scope, Modality.OBSERVED, key.second,
                )
            return id to party.submit(now, key = id) { Patch("add", mapOf(id to subject)) }
        } finally {
            pending.update { it - key }
        }
    }

    fun refresh(party: Party, id: WorkId, now: Long): Outcome = party.submit(now) { view ->
        val subject = view.get<Subject>(id)
        val address = subject.address?.let(SubjectAddress::parse) ?: refuse(id, "$id has no address")
        Patch("observe", mapOf(id to subject.copy(extent = adapter(address).extent(address))))
    }
}
