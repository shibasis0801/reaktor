@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanCompletion
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanDocument
import dev.shibasis.reaktor.conductor.workspace.PlanMember
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.facets.CommitmentPort
import dev.shibasis.reaktor.conductor.workspace.facets.PlanRows
import dev.shibasis.reaktor.conductor.workspace.resolvePlanMember
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.LIVE
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.Observed
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Transition
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.Vocabulary
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.evaluate
import dev.shibasis.reaktor.work.graph.fnv
import dev.shibasis.reaktor.work.graph.independence
import dev.shibasis.reaktor.work.graph.requireAdmitted
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

val PlanVocabulary = Vocabulary("plans", listOf("Intent", "Item"))

internal const val PlanSteward = "Plan steward"

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanEntry")
internal data class PlanEntry(
    override val subject: WorkId,
    override val delivered: WorkId,
    override val ready: WorkId,
    val done: WorkId,
    val contributes: WorkId,
    override val commitment: WorkId,
) : CommitmentPort

internal fun personsDecide(creditor: BoardActor, debtor: BoardActor?): Boolean =
    creditor.kind == BoardActorKind.Person && (debtor == null || PlanLedger.key(debtor) != PlanLedger.key(creditor))

internal object PlanLedger {
    private const val FileScheme = "file:"

    fun key(actor: BoardActor): String = actor.principal?.let { "${actor.kind}-principal:$it" } ?: legacyKey(actor)

    fun legacyKey(actor: BoardActor): String = "${actor.kind}:${actor.session ?: actor.agent ?: actor.name}"

    private class Book(
        val scope: WorkId,
        val root: WorkId,
        val entries: Map<String, PlanEntry>,
        val adders: Map<String, BoardActor?>,
    )

    private class Ledgered(
        val snapshot: Snapshot,
        val slot: Int,
        val workspace: WorkId,
        val books: Map<String, Book>,
        val members: Map<WorkId, PlanMember>,
    ) {
        private fun with(next: Snapshot) = Ledgered(next, slot, workspace, books, members)

        fun settle(now: Long, claims: Collection<WorkId>, history: MutableList<JournalEntry>): Ledgered {
            val view = View(snapshot, now)
            val settled = LinkedHashMap<WorkId, Element>()
            for (book in books.values) for (entry in book.entries.values) {
                val owed = (snapshot[entry.commitment] as Commits).takeIf { it.state in LIVE } ?: continue
                settled[entry.commitment] = owed.copy(state =
                    if (owed.terms.antecedent?.let(view::holds) != false) State.ACTIVE else State.CONDITIONAL)
            }
            claims.forEach { id -> (snapshot[id] as? Attests)?.let { settled[id] = it.copy(independence = view.independence(it.verifier, it.proposition)) } }
            if (settled.isEmpty()) return this
            val observed = settled.entries.mapNotNull { (id, element) -> (element as? Commits)?.takeIf { it.state in LIVE }?.let { id to it } }
                .associate { (id, owed) -> id to owed.terms.conditions().flatMapTo(HashSet()) { (_, expr) -> snapshot.evaluate(expr, now).reads.toSet() } }
            return with(snapshot.historical("settle", settled, now, history, observed))
        }

        companion object {
            fun start(now: Long, base: Snapshot, history: MutableList<JournalEntry>): Ledgered {
                PlanData.root(base)?.let { workspace ->
                    val members = PlanData.members(base).associateBy { it.id }
                    return Ledgered(base, base.highestSlot() + 1, workspace, emptyMap(), members)
                }
                val workspace = WorkId(base.highestSlot() + 1)
                val opened = base.historical("plans", mapOf(workspace to Scope("plans", ROOT)), now, history)
                return Ledgered(opened, workspace.slot + 1, workspace, emptyMap(), emptyMap())
            }
        }
    }

    private class Writer(private val from: Ledgered, private val now: Long) {
        private val snapshot = from.snapshot
        private val revision = snapshot.sequence + 1
        private var slot = from.slot
        private val writes = LinkedHashMap<WorkId, Element>()
        private val members = LinkedHashMap(from.members)
        private val files = LinkedHashMap<String, WorkId>()
        private val books = LinkedHashMap<String, Book>()
        val claims = ArrayList<WorkId>()
        val reviewEvidence = HashMap<String, MutableMap<String, WorkId>>()

        private fun reserve() = WorkId(slot++)

        private fun add(element: Element) = reserve().also { writes[it] = element }

        private fun current(id: WorkId): Element? = writes[id] ?: snapshot[id]

        private fun put(id: WorkId, element: Element) {
            if (current(id) != element) writes[id] = element
        }

        fun member(actor: BoardActor): PlanMember {
            val current = members.values.resolvePlanMember(actor, recorded = true)
            val member = if (current == null) {
                val id = add(Actor(actor.name, roleOf(actor.kind), from.workspace, avatar = actor.photoUrl))
                PlanMember(actor, id, add(Grants(Store.ENGINE, id, Right.entries.toSet() - Right.ACT_FOR, from.workspace)))
            } else if (current.principal == null && actor.principal != null) current.copy(principal = actor.principal)
            else current
            members[member.id] = member
            return member
        }

        private fun file(path: String) = files.getOrPut(path) {
            add(Subject(Kind.STATE, path, Files, "Subject", null, from.workspace, address = "$FileScheme$path"))
        }

        fun structure(plan: WorkPlan, history: PlanHistory?) {
            val scope = add(Scope(plan.title, from.workspace))
            val root = reserve()
            val entries = plan.items.associate { item ->
                val address = "plan:${plan.thread}#${item.id}"
                item.id to PlanEntry(add(Subject(Kind.STATE, address, PlanVocabulary, "Item", null, scope, Modality.INTENDED, address)),
                    reserve(), reserve(), reserve(), reserve(), reserve())
            }
            PlanStructure.elements(plan, scope, root, entries, ::put)
            val policy = history?.policy ?: PlanPolicy.Default
            val adders = plan.items.mapNotNull { item ->
                val adder = history?.adders?.get(item.id) ?: plan.originalAdder(item.id)
                if (adder != null || policy == PlanPolicy.ContextOwnerOrAdder) item.id to adder else null
            }.toMap()
            if (policy == PlanPolicy.ContextOwnerOrAdder) adders.values.filterNotNull().forEach(::member)
            val awards = HashMap<WorkId, WorkId>()
            plan.items.forEach { item ->
                val adder = if (policy == PlanPolicy.Default) plan.createdBy else adders[item.id]
                val creditor = policy.creditor(adder, history?.contextOwner)?.let(::member)
                val creditorId = creditor?.id ?: Store.ENGINE
                val authority = awards.getOrPut(creditorId) {
                    val steward = add(Actor(PlanSteward, ActorRole.SERVICE, scope))
                    add(Grants(creditorId, steward, setOf(Right.DECIDE), scope))
                }
                val entry = entries.getValue(item.id)
                put(entry.commitment, Commits(
                    Terms(null, creditorId, entry.delivered, entry.ready, lease = setOf(entry.subject),
                        creditorDecides = policy != PlanPolicy.Default || creditor?.let { personsDecide(it.actor, null) } == true,
                        standingAward = authority),
                    creditor?.grant ?: Store.ENGINE_GRANT, creditorId, scope,
                ))
            }
            books[plan.thread] = Book(scope, root, entries, adders)
        }

        fun states(plan: WorkPlan, history: PlanHistory?) {
            val book = books.getValue(plan.thread)
            val pending = history?.reviews.orEmpty().filter { it.state == PlanReviewState.Pending }.associateBy { it.item }
            plan.items.forEach { item ->
                val entry = book.entries.getValue(item.id)
                val owed = current(entry.commitment) as Commits
                val creditor = members[owed.creditor]
                val review = pending[item.id]
                val debtor = when (item.status) {
                    PlanStatus.Doing -> member(review?.report?.by ?: item.lease?.by ?: item.by ?: creditor?.actor ?: plan.createdBy)
                    PlanStatus.Done -> member(item.completion?.by ?: item.by ?: creditor?.actor ?: plan.createdBy)
                    PlanStatus.Todo, PlanStatus.Dropped -> null
                }
                val state = stateOf(item.status)
                val closed = state == State.DISCHARGED || state == State.RELEASED
                put(entry.commitment, owed.copy(
                    terms = owed.terms.copy(debtor = debtor?.id,
                        creditorDecides = history?.policy == PlanPolicy.ContextOwnerOrAdder ||
                            (creditor?.let { it.actor.kind == BoardActorKind.Person && it.id != debtor?.id } ?: owed.terms.creditorDecides)),
                    authority = debtor?.grant ?: owed.authority,
                    state = state, consented = true, inReview = review != null, reviewSince = review?.report?.at,
                    closedAt = item.changedAt.takeIf { closed },
                    reason = item.reason.takeIf { item.status == PlanStatus.Dropped && it.isNotEmpty() },
                ))
                val completion = review?.report ?: item.completion ?: return@forEach
                val (record, verifier) = record(completion, book.scope)
                val claim = add(Attests(record, entry.delivered, verifier, Truth.HOLDS, linkedSetOf(entry.subject) + completion.files.map(::file),
                    if (item.status == PlanStatus.Done || review != null) revision else 0L, book.scope))
                claims += claim
                val approved = history?.reviews.orEmpty().lastOrNull {
                    it.item == item.id && it.state == PlanReviewState.Approved && it.report == completion
                }
                (review ?: approved)?.let { reviewEvidence.getOrPut(plan.thread, ::HashMap)[it.id] = claim }
            }
            history?.reviews.orEmpty().filter { it.state != PlanReviewState.Pending }.forEach { review ->
                if (plan.item(review.item)?.completion != review.report) record(review.report, book.scope)
            }
        }

        private fun record(completion: PlanCompletion, scope: WorkId): Pair<WorkId, WorkId> {
            val source = member(completion.by).id
            return add(Record(fnv(completion.summary), source, completion.at, completion.summary, scope)) to source
        }

        fun finish(verb: String, history: MutableList<JournalEntry>): Ledgered {
            val next = if (writes.isEmpty()) snapshot else snapshot.historical(verb, writes, now, history)
            return Ledgered(next, slot, from.workspace, books, members)
        }
    }

    internal fun import(graph: WorkGraph, plans: Collection<WorkPlan>, now: Long, archives: Map<String, WorkPlan> = emptyMap(),
        histories: Map<String, PlanHistory> = emptyMap()) {
        val at = graph.store.snapshot()
        val hasRoot = PlanData.root(at) != null
        if (hasRoot && histories.isEmpty()) return
        val history = ArrayList<JournalEntry>()
        val rows = LinkedHashMap<WorkId, Element>()
        val updates = mutableListOf<Triple<WorkId, WorkId, PlanDocument>>()
        val learnedAdders = LinkedHashSet<BoardActor>()
        val sorted = plans.sortedBy { it.thread }.map { plan ->
            val pending = histories[plan.thread]?.reviews.orEmpty().filter { it.state == PlanReviewState.Pending }.mapTo(HashSet()) { it.item }
            if (pending.isEmpty()) plan else plan.copy(items = plan.items.map { item ->
                if (item.id in pending) item.copy(lease = null, completion = null) else item
            })
        }.filter { plan ->
            val (id, scope, existing) = PlanData.document(at, plan.thread) ?: return@filter true
            val row = histories.getValue(plan.thread)
            require(existing.project(at) == plan && existing.policy == row.policy && existing.reviews == row.reviews &&
                existing.archive == row.archive && row.adders.all { (item, adder) ->
                    val recorded = existing.adder(item)
                    recorded == adder || recorded == null && existing.policy == PlanPolicy.ContextOwnerOrAdder
                }) {
                "Plan ${plan.thread} already exists with different history"
            }
            val added = row.adders.filterKeys { existing.adder(it) == null }
            if (added.isNotEmpty()) {
                updates += Triple(id, scope, existing.copy(adders = existing.adders + added))
                learnedAdders.addAll(added.values)
            }
            false
        }
        if (hasRoot && sorted.isEmpty() && updates.isEmpty()) return
        val start = Ledgered.start(now, at, history)
        val writer = Writer(start, now)
        learnedAdders.forEach(writer::member)
        sorted.forEach { writer.structure(it, histories[it.thread]) }
        sorted.forEach { writer.states(it, histories[it.thread]) }
        val mapped = writer.finish("import", history).settle(now, writer.claims, history)
        graph.store.loadHistory(history)
        graph.liveness.rebuild(mapped.snapshot)
        for ((id, scope, update) in updates) rows.putAll(PlanRows(graph, scope).write(id, update))
        val memberRows = PlanData.memberRows(at).associate { (row, member) -> member.id to row }
        mapped.members.filter { (id, member) -> start.members[id] != member }.values.forEach { member ->
            rows[memberRows[member.id] ?: graph.store.allocate()] = PlanData.member(mapped.workspace, member)
        }
        sorted.forEach { plan ->
            val book = mapped.books.getValue(plan.thread)
            val row = histories[plan.thread]
            val document = PlanDocument.from(
                mapped.snapshot, plan, book.root, book.entries, archive = row?.archive ?: archives[plan.thread],
                policy = row?.policy ?: PlanPolicy.Default, adders = book.adders, reviews = row?.reviews.orEmpty(),
                reviewEvidence = writer.reviewEvidence[plan.thread].orEmpty(),
            )
            rows.putAll(PlanRows(graph, book.scope).write(graph.store.allocate(), document))
        }
        if (rows.isNotEmpty()) graph.engine.submit(now) { Patch("import-plan-metadata", rows) }.requireAdmitted()
    }

    private fun Snapshot.historical(
        verb: String,
        writes: Map<WorkId, Element>,
        at: Long,
        history: MutableList<JournalEntry>,
        observed: Map<WorkId, Set<dev.shibasis.reaktor.work.graph.Predicate>> = emptyMap(),
    ): Snapshot {
        val entry = JournalEntry(
            Transition(sequence + 1, verb, Store.ENGINE, null, emptyList(), at),
            writes.map { (id, element) -> Write(id, element) },
            observed.map { (id, predicates) -> Observed(id, predicates.sortedBy { it.index }) },
        )
        history.add(entry)
        return apply(entry)
    }

    private fun Snapshot.holds(proposition: WorkId, now: Long) = evaluate(proposition, now).truth == Truth.HOLDS

    private fun roleOf(kind: BoardActorKind) = when (kind) {
        BoardActorKind.Person -> ActorRole.PERSON
        BoardActorKind.Agent -> ActorRole.AGENT
        BoardActorKind.Schedule -> ActorRole.SERVICE
    }

    private fun stateOf(status: PlanStatus) = when (status) {
        PlanStatus.Todo -> State.PROPOSED
        PlanStatus.Doing -> State.ACTIVE
        PlanStatus.Done -> State.DISCHARGED
        PlanStatus.Dropped -> State.RELEASED
    }
}
