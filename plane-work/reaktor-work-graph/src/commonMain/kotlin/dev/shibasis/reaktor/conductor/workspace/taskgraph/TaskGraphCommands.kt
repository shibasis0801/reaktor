@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.taskgraph

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.WorkflowContract
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.TaskCoordination
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.TaskKind
import dev.shibasis.reaktor.conductor.workspace.TaskOutcome
import dev.shibasis.reaktor.conductor.workspace.TaskPlan
import dev.shibasis.reaktor.conductor.workspace.TaskState
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Decides
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.LIVE
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.OPEN
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.evidencePolicy
import dev.shibasis.reaktor.work.graph.liveHolds
import dev.shibasis.reaktor.work.graph.requireAdmitted
import kotlinx.serialization.json.JsonPrimitive

internal class TaskGraphCommands(private val work: WorkGraph, private val now: Long) {
    private val engine = work.engine
    private val start = work.store.snapshot()
    private val root = checkNotNull(TaskGraphLedger.root(start))
    private val board = TaskGraphLedger.board(start)
    private val graphs = TaskGraphLedger.graphs(start).associateBy { it.third.graph.id }
    private val tasks = TaskGraphLedger.tasks(start).associateBy { it.third.metadata.id }

    fun write(
        value: TaskGraph?, changed: List<BoardTask>, removed: List<String>, ledger: BoardLedger,
        coordination: TaskCoordination? = null, archived: Set<String> = emptySet(),
        decompositions: List<TaskDecomposition> = emptyList()
    ) {
        val writes = linkedMapOf<WorkId, Element>(board.first to TaskGraphLedger.board(root, ledger))
        if (value == null) {
            changed.forEach { task ->
                val prior = tasks[task.id]
                val id = prior?.first ?: work.store.allocate()
                writes[id] =
                    TaskGraphLedger.task(prior?.second ?: root, BoardTaskDocument.from(task, prior?.third?.obligation))
            }
        } else {
            val old = graphs[value.id]
            val scope = old?.second ?: engine.add(Scope(value.title, root), now).made()
            val creditor =
                old?.third?.creditor ?: engine.add(Actor(value.createdBy.name, ActorRole.PERSON, scope), now).made()
            val resource = old?.third?.resource ?: value.envelope.tokens?.takeIf { it > 0 }
                ?.let { engine.add(Resource("Tokens", it, scope), now).made() }
            val groups = old?.third?.delegations.orEmpty().toMutableList()
            val document = TaskGraphDocument(
                value, coordination ?: old?.third?.coordination ?: TaskCoordination(),
                creditor = creditor, resource = resource
            )
            val oldMembers = tasks.values.filter {
                it.second == scope && !it.third.archived
            }.associateBy { it.third.metadata.id }
            val current = oldMembers.mapValues { it.value.third.project(start) }
            val members = current.toMutableMap()
            removed.forEach(members::remove)
            changed.forEach { members[it.id] = it }
            val entries = LinkedHashMap<String, TaskObligation>()
            members.forEach { (id, task) ->
                val previous = oldMembers[id]?.third?.obligation
                val before = current[id]?.graph
                val desired = requireNotNull(task.graph)
                entries[id] = when {
                    previous == null -> create(scope, document, task)

                    before?.state != desired.state &&
                        (desired.state == TaskState.Pending || commitment(previous).state !in OPEN) ->
                        retry(document, previous)

                    else -> previous
                }
            }
            for (portion in decompositions) {
                val children = portion.children.filterTo(linkedSetOf(), entries::containsKey)
                if (children.isEmpty() || portion.task !in entries) continue
                val selection = portion.task.takeIf { portion.selection }
                val completion = selection?.let { QueryExpr.Holds(entries.getValue(it).delivered) }
                    ?: QueryExpr.All(children.map { QueryExpr.Holds(entries.getValue(it).delivered) })
                val group = decompose(document, scope, portion.task, children, entries, completion, selection)
                groups += group
            }
            for (task in changed) {
                val entry = entries.getValue(task.id)
                val plan = requireNotNull(task.graph)
                val review = plan.repairOf?.let(current::get)?.graph ?: continue
                if (review.contract != WorkflowContract.Decision || review.outcome?.verdict != "repair" ||
                    plan.state != TaskState.Pending || current[task.id]?.graph?.repairOf == plan.repairOf
                ) {
                    continue
                }
                val rejected = requireNotNull(oldMembers[plan.repairOf]?.third?.obligation).commitment
                require(
                    review.attempt <= value.envelope.repairRounds &&
                        work.store.view(now).evaluate(QueryExpr.Decided(rejected, Stance.REJECT)) == Truth.HOLDS
                ) {
                    "A repair requires a rejection inside the graph's repair limit"
                }
                require(
                    work.store.snapshot().subjectsAt("task-repair:$rejected").none { (_, subject) ->
                        subject.scope == scope
                    }
                ) { "That rejection already opened a repair" }
                engine.add(
                    Subject(
                        Kind.STATE, task.title, TaskGraphLedger.vocabulary, "Task", extent = null, scope = scope,
                        address = "task-repair:$rejected"
                    ),
                    now
                ).made()
                entries[task.id] = entry.copy(rejected = rejected)
                if (commitment(entry).parent == null) {
                    groups +=
                        decompose(document, scope, task.id, setOf(task.id), entries, QueryExpr.Holds(entry.delivered))
                }
            }
            val structure = linkedMapOf<WorkId, Element>()
            for ((id, entry) in entries) {
                val task = members.getValue(id)
                val plan = requireNotNull(task.graph)
                val prerequisites = TaskGraphLedger.prerequisites(plan, entries, members).query
                val query =
                    entry.rejected?.let { QueryExpr.All(listOf(QueryExpr.Decided(it, Stance.REJECT), prerequisites)) }
                        ?: prerequisites
                val next = Proposition("$id may start", scope, query = query)
                if (work.store.snapshot()[entry.ready] != next) structure[entry.ready] = next
            }
            if (structure.isNotEmpty()) {
                engine.submit(now) {
                    Patch("taskgraph.antecedents", structure)
                }.requireAdmitted()
            }
            for (task in changed) {
                val id = oldMembers[task.id]?.first ?: work.store.allocate()
                val entry = entries.getValue(task.id)
                val before = current[task.id]
                transition(document, task, before, entry, entries)
                writes[id] = TaskGraphLedger.task(scope, BoardTaskDocument.from(task, entry))
            }
            for (id in removed) {
                val oldTask = oldMembers[id] ?: continue
                oldTask.third.obligation?.let { entry ->
                    val owed = commitment(entry)
                    if (owed.state in OPEN) creditor(entry).release(entry.commitment, now).requireAdmitted()
                }
                writes[oldTask.first] = TaskGraphLedger.task(scope, oldTask.third.copy(archived = true))
            }
            settleDecompositions(document, groups, entries)
            writes[old?.first ?: work.store.allocate()] =
                TaskGraphLedger.graph(scope, document.copy(delegations = groups))
        }
        for (id in archived) {
            val row = graphs.getValue(id)
            writes[row.first] = TaskGraphLedger.graph(row.second, row.third.copy(archived = true))
            val authority = authority(requireNotNull(row.third.creditor), row.second)
            tasks.values.filter { it.second == row.second && !it.third.archived }.forEach { task ->
                task.third.obligation?.let { entry ->
                    if (commitment(entry).state in OPEN) authority.release(entry.commitment, now).requireAdmitted()
                }
                writes[task.first] = TaskGraphLedger.task(task.second, task.third.copy(archived = true))
            }
            for (group in row.third.delegations) {
                if ((work.store.snapshot()[group.obligation] as Commits).state in OPEN) {
                    authority.release(group.obligation, now).requireAdmitted()
                }
            }
        }
        engine.submit(now) { Patch("taskgraph.write", writes) }.requireAdmitted()
    }

    private fun decompose(
        graph: TaskGraphDocument, scope: WorkId, anchor: String, children: Set<String>,
        entries: MutableMap<String, TaskObligation>, completion: QueryExpr, selection: String? = null
    ): TaskDelegation {
        val actor = requireNotNull(graph.creditor)
        val authority = authority(actor, scope)
        val result = engine.add(Proposition("$anchor delegated work", scope, query = completion), now).made()
        val subjects = children.mapTo(linkedSetOf()) { entries.getValue(it).subject }
        val parent = authority.propose(
            Terms(
                actor, actor, result, lease = subjects,
                creditorDecides = true, category = "taskgraph-decomposition"
            ),
            now
        ).made()
        authority.commit(parent, now).requireAdmitted()
        for (id in children) {
            val entry = entries.getValue(id)
            val terms = commitment(entry).terms
            authority.decline(entry.commitment, "Delegated within $anchor", now).requireAdmitted()
            entries[id] = entry.copy(commitment = authority.delegate(parent, terms, now).made())
        }
        return TaskDelegation(parent, children, selection)
    }

    private fun settleDecompositions(graph: TaskGraphDocument, groups: MutableList<TaskDelegation>, entries: Map<String, TaskObligation>) {
        val closed = ArrayList<TaskDelegation>()
        for (group in groups) {
            val participants =
                group.children.mapNotNull(entries::get) + listOfNotNull(group.selection?.let(entries::get))
            if (participants.any { commitment(it).state in OPEN }) continue
            val obligation = work.store.snapshot()[group.obligation] as Commits
            val creditor = authority(requireNotNull(graph.creditor), obligation.scope)
            if (work.store.view(now).accepted(obligation.terms) == Truth.HOLDS) {
                creditor.decide(
                    group.obligation, Stance.ADOPT, now,
                    considered = participants.map { it.commitment }
                ).second.requireAdmitted()
            } else {
                creditor.release(group.obligation, now).requireAdmitted()
            }
            closed += group
        }
        groups.removeAll(closed.toSet())
    }

    private fun create(scope: WorkId, graph: TaskGraphDocument, task: BoardTask): TaskObligation {
        val plan = requireNotNull(task.graph)
        val creditor = requireNotNull(graph.creditor)
        val seat = engine.add(
            Actor(
                plan.resolvedSeat?.seat?.profile ?: plan.seat?.profile ?: task.title,
                if (plan.kind == TaskKind.Gate) ActorRole.PERSON else ActorRole.AGENT, scope
            ),
            now
        ).made()
        val grant = budgetGrant(graph, seat, scope)
        val subject = engine.add(Subject(Kind.STATE, task.title, TaskGraphLedger.vocabulary, "Task", TaskGraphLedger.mark(task), scope), now).made()
        val ready = engine.add(Proposition("${task.id} may start", scope, query = QueryExpr.Const(Truth.UNKNOWN)), now).made()
        val delivered = work.store.allocate()
        engine.submit(now) {
            Patch(
                "taskgraph.acceptance",
                mapOf(delivered to TaskGraphLedger.delivery(task, scope, delivered, subject, creditor)),
            )
        }.requireAdmitted()
        val actor = authority(creditor, scope)
        val commitment = actor.propose(Terms(seat, creditor, delivered, ready, lease = setOf(subject), creditorDecides = true), now).made()
        return TaskObligation(subject, ready, delivered, commitment, creditor, seat, grant, graph.resource)
    }

    private fun retry(graph: TaskGraphDocument, entry: TaskObligation): TaskObligation {
        val previous = commitment(entry)
        if (previous.state in
            OPEN
        ) {
            seat(entry).cancel(entry.commitment, "Superseded by a new attempt", now).requireAdmitted()
        }
        val scope = previous.scope
        val authority = authority(requireNotNull(graph.creditor), scope)
        val parent = previous.parent?.takeIf { (work.store.snapshot()[it] as Commits).state in LIVE }
        val replacement = if (parent == null) {
            authority.propose(previous.terms, now).made()
        } else {
            authority.delegate(parent, previous.terms, now).made()
        }
        val writer = if (parent == null) engine else authority
        writer.write(entry.subject, now) {
            (it as Subject).copy(extent = JsonPrimitive(work.store.snapshot().sequence))
        }.requireAdmitted()
        val grant = if (entry.resource == null) entry.grant else budgetGrant(graph, entry.seat, scope)
        return entry.copy(commitment = replacement, grant = grant)
    }

    private fun budgetGrant(graph: TaskGraphDocument, seat: WorkId, scope: WorkId) =
        engine.grant(
            seat, setOf(Right.WRITE, Right.RESERVE), scope, now,
            budget = graph.resource?.let { resource ->
                mapOf(resource to requireNotNull(graph.graph.envelope.tokens))
            }.orEmpty()
        ).made()

    private fun transition(
        graph: TaskGraphDocument, task: BoardTask, before: BoardTask?, entry: TaskObligation,
        entries: Map<String, TaskObligation>
    ) {
        val wanted = requireNotNull(task.graph)
        val old = before?.graph
        val mark = TaskGraphLedger.mark(task)
        val subject = work.store.snapshot()[entry.subject] as Subject
        if (mark != subject.extent) {
            val party = when {
                commitment(entry).state == State.ACTIVE -> seat(entry)
                work.store.snapshot().leaseHolder(entry.subject) != null -> creditor(entry)
                else -> engine
            }
            party.write(entry.subject, now) { subject.copy(extent = mark) }.requireAdmitted()
        }
        if (wanted.state != old?.state) {
            when (wanted.state) {
                TaskState.Pending -> Unit
                TaskState.Running, TaskState.Waiting, TaskState.Limited -> activate(graph, entry, wanted)
                TaskState.Succeeded -> complete(graph, task, entry, entries)
                TaskState.Failed -> seat(entry).fail(entry.commitment, wanted.outcome?.summary ?: wanted.note.orEmpty(), now).requireAdmitted()
                TaskState.Skipped -> creditor(entry).release(entry.commitment, now).requireAdmitted()
                TaskState.Cancelled -> seat(entry).cancel(entry.commitment, "The task was cancelled", now).requireAdmitted()
            }
        }
    }

    private fun activate(graph: TaskGraphDocument, entry: TaskObligation, plan: TaskPlan) {
        val actor = seat(entry)
        val requested = (plan.resolvedSeat?.seat ?: plan.seat)?.budget?.maxTokens
        val at = work.store.snapshot()
        val resource = entry.resource
        if (plan.state == TaskState.Running && requested != null && resource != null) {
            val refusal = TaskGraphLedger.tokenRefusal(at, graph, entry.commitment, requested, now)
            require(refusal == null) { refusal.orEmpty() }
            val held = at.liveHolds(resource, now).filter { it.commitment == entry.commitment }.sumOf { it.amount }
            if (requested >
                held
            ) {
                actor.reserve(entry.commitment, resource, requested - held, now, NEVER, now)
                    .second.requireAdmitted()
            }
        }
        if (commitment(entry).state == State.PROPOSED) actor.commit(entry.commitment, now).requireAdmitted()
    }

    private fun complete(graph: TaskGraphDocument, task: BoardTask, entry: TaskObligation, entries: Map<String, TaskObligation>) {
        val plan = requireNotNull(task.graph)
        activate(graph, entry, plan)
        require(commitment(entry).state == State.ACTIVE) { "${task.id} still waits for its prerequisites" }
        val actor = seat(entry)
        val text = ConductorJson.encodeToString(
            TaskOutcome.serializer(),
            plan.outcome ?: TaskOutcome(summary = task.title)
        )
        bindDelivery(task, entry)
        val record = actor.recordReport(entry.commitment, text, now, setOf(entry.subject)).made()
        val creditor = creditor(entry)
        val evidence = creditor.attest(entry.delivered, text, Truth.HOLDS, now, setOf(entry.subject, record)).made()
        plan.outcome?.selectedTask?.let { id ->
            require(id in plan.choices && id in entries) { "The selected task is not an alternative" }
            val choice = entries.getValue(id)
            require(commitment(choice).state == State.DISCHARGED) { "The selected task has not succeeded" }
            val snapshot = work.store.snapshot()
            val previous = snapshot.incident(entry.delivered).lastOrNull {
                (snapshot[it] as? Decides)?.choice == entry.delivered
            }
            creditor.decide(
                entry.delivered, Stance.ADOPT, now, considered = listOf(evidence, choice.commitment),
                party = choice.seat, supersedes = previous
            ).second.requireAdmitted()
        }
        val repair = plan.contract == WorkflowContract.Decision && plan.outcome?.verdict == "repair"
        creditor.decide(
            entry.commitment, if (repair) Stance.REJECT else Stance.ADOPT,
            now, considered = listOf(evidence)
        ).second.requireAdmitted()
        if (repair) creditor.release(entry.commitment, now).requireAdmitted()
    }

    private fun commitment(entry: TaskObligation) = work.store.snapshot()[entry.commitment] as Commits

    private fun seat(entry: TaskObligation) = work.party(entry.seat, entry.grant)

    private fun bindDelivery(task: BoardTask, entry: TaskObligation) {
        val snapshot = work.store.snapshot()
        val work = commitment(entry)
        require(work.debtor == entry.seat && work.authority == entry.grant && work.creditor == entry.creditor)
        require(entry.subject in work.terms.lease && work.terms.consequent == entry.delivered)
        require((snapshot[entry.subject] as Subject).extent == TaskGraphLedger.mark(task))
        val expected = TaskGraphLedger.delivery(task, work.scope, entry.delivered, entry.subject, entry.creditor)
        val current = snapshot[entry.delivered] as Proposition
        if (current.evidencePolicy == null) {
            engine.write(entry.delivered, now) { expected }.requireAdmitted()
        } else {
            require(current.evidencePolicy == expected.evidencePolicy)
        }
    }

    private fun creditor(entry: TaskObligation) = authority(entry.creditor, commitment(entry).scope)

    private fun authority(actor: WorkId, scope: WorkId): Party {
        val grant = work.store.snapshot().all<Grants>().firstOrNull { (_, grant) ->
            grant.grantee == actor && grant.over == scope && Right.DECIDE in grant.rights &&
                Right.ATTEST in grant.rights && grant.live(now)
        }?.first ?: engine.grant(actor, setOf(Right.WRITE, Right.DECIDE, Right.ACCEPT, Right.ATTEST), scope, now).made()
        return work.party(actor, grant)
    }

    private fun Pair<WorkId, Outcome>.made(): WorkId {
        second.requireAdmitted()
        return first
    }
}
