@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.taskgraph

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardStage
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.TaskCondition
import dev.shibasis.reaktor.conductor.workspace.TaskCoordination
import dev.shibasis.reaktor.conductor.workspace.TaskDependency
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.TaskKind
import dev.shibasis.reaktor.conductor.workspace.TaskOutcome
import dev.shibasis.reaktor.conductor.workspace.TaskPlan
import dev.shibasis.reaktor.conductor.workspace.TaskState
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.facets.CommitmentPort
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Budget
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.EvidencePolicy
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Stance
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
import dev.shibasis.reaktor.work.graph.liveHolds
import dev.shibasis.reaktor.work.graph.verifiedProposition
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardLedger")
internal data class BoardLedger(val revision: Long = 0, val next: Int = 1, val graphs: Int = 1)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskDelegation")
internal data class TaskDelegation(val obligation: WorkId, val children: Set<String>, val selection: String? = null)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphDocument")
internal data class TaskGraphDocument(
    val graph: TaskGraph,
    val coordination: TaskCoordination = TaskCoordination(),
    val archived: Boolean = false,
    val creditor: WorkId? = null,
    val resource: WorkId? = null,
    val delegations: List<TaskDelegation> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskObligation")
internal data class TaskObligation(
    override val subject: WorkId,
    override val ready: WorkId,
    override val delivered: WorkId,
    override val commitment: WorkId,
    val creditor: WorkId,
    val seat: WorkId,
    val grant: WorkId,
    val resource: WorkId? = null,
    val rejected: WorkId? = null,
) : CommitmentPort

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardTaskDocument")
internal data class BoardTaskDocument(val metadata: BoardTask, val obligation: TaskObligation? = null, val archived: Boolean = false) {
    fun project(at: Snapshot): BoardTask {
        val plan = metadata.graph ?: return metadata
        val entry = requireNotNull(obligation)
        val attempt = entry.commitment
        val commitment = entry.resolve(at)
        val state = when (commitment.state) {
            State.PROPOSED -> TaskState.Pending

            State.CONDITIONAL -> plan.state.takeIf { it == TaskState.Waiting || it == TaskState.Limited }
                ?: TaskState.Pending

            State.ACTIVE -> plan.state

            State.DISCHARGED -> TaskState.Succeeded

            State.VIOLATED -> TaskState.Failed

            State.RELEASED -> if (View(at, plan.changedAt).evaluate(QueryExpr.Decided(attempt, Stance.REJECT)) ==
                Truth.HOLDS
            ) {
                TaskState.Succeeded
            } else {
                TaskState.Skipped
            }

            State.DECLINED -> TaskState.Skipped

            State.CANCELLED -> TaskState.Cancelled
        }
        return metadata.copy(graph = plan.copy(state = state))
    }

    companion object {
        fun from(row: BoardTask, obligation: TaskObligation?, archived: Boolean = false): BoardTaskDocument {
            val plan = row.graph
            val phase = plan?.state?.takeIf { it in setOf(TaskState.Running, TaskState.Waiting, TaskState.Limited) }
            return BoardTaskDocument(row.copy(graph = plan?.copy(state = phase ?: TaskState.Pending)), obligation, archived)
        }
    }
}

internal object TaskGraphLedger {
    val vocabulary = Vocabulary("taskgraphs", listOf("Intent", "Task"))
    private const val Index = "taskboard"
    private const val Graph = "taskgraph:"
    private const val Task = "board-task:"

    fun root(at: Snapshot): WorkId? = at.childScope(ROOT, Index)

    fun board(id: WorkId, ledger: BoardLedger) = Subject(
        Kind.STATE, Index, vocabulary, "Intent", ConductorJson.encodeToJsonElement(BoardLedger.serializer(), ledger), id, address = Index,
    )

    fun graph(id: WorkId, document: TaskGraphDocument) = Subject(
        Kind.STATE, document.graph.title, vocabulary, "Intent",
        ConductorJson.encodeToJsonElement(TaskGraphDocument.serializer(), document), id,
        address = Graph + document.graph.id,
    )

    fun task(id: WorkId, document: BoardTaskDocument) = Subject(
        Kind.STATE, document.metadata.title, vocabulary, "Task",
        ConductorJson.encodeToJsonElement(BoardTaskDocument.serializer(), document), id,
        address = Task + document.metadata.id,
    )

    fun board(at: Snapshot): Pair<WorkId, BoardLedger> = at.subjectsAt(Index)
        .first { (_, element) -> element.vocabulary == vocabulary }
        .let { (id, element) ->
            id to
                ConductorJson.decodeFromJsonElement(BoardLedger.serializer(), requireNotNull(element.extent))
        }

    fun graphs(at: Snapshot): Sequence<Triple<WorkId, WorkId, TaskGraphDocument>> = at.subjectsIn(Graph.removeSuffix(":")).mapNotNull { (id, row) ->
        if (row.vocabulary != vocabulary || row.address?.startsWith(Graph) != true) return@mapNotNull null
        Triple(id, row.scope, ConductorJson.decodeFromJsonElement(TaskGraphDocument.serializer(), requireNotNull(row.extent)))
    }

    fun tasks(at: Snapshot): Sequence<Triple<WorkId, WorkId, BoardTaskDocument>> = at.subjectsIn(Task.removeSuffix(":")).mapNotNull { (id, row) ->
        if (row.vocabulary != vocabulary || row.address?.startsWith(Task) != true) return@mapNotNull null
        Triple(id, row.scope, ConductorJson.decodeFromJsonElement(BoardTaskDocument.serializer(), requireNotNull(row.extent)))
    }

    fun tokenRefusal(at: Snapshot, graph: TaskGraphDocument, commitment: WorkId, requested: Long, now: Long): String? {
        val resource = graph.resource ?: return null
        val holds = at.liveHolds(resource, now)
        val own = holds.filter { it.commitment == commitment }.sumOf { it.amount }
        val unspent = (requireNotNull(graph.graph.envelope.tokens) - graph.graph.tokensUsed.coerceAtLeast(0)).coerceAtLeast(0)
        val remaining = own + (unspent - holds.sumOf { it.amount }).coerceAtLeast(0)
        return "The task graph has $remaining tokens available for a $requested token seat".takeIf {
            requested >
                remaining
        }
    }

    fun import(work: WorkGraph, ledger: BoardLedger, graphs: List<TaskGraphDocument>, tasks: List<BoardTaskDocument>, now: Long) {
        val at = work.store.snapshot()
        if (root(at) != null) return
        val writes = LinkedHashMap<WorkId, Element>()
        fun add(element: Element) = work.store.allocate().also { writes[it] = element }
        val root = add(Scope(Index, ROOT))
        add(board(root, ledger))
        require(
            graphs.map { it.graph.id }.distinct().size == graphs.size &&
                tasks.map { it.metadata.id }.distinct().size == tasks.size
        ) { "Legacy task graphs repeat an id" }
        val scopes = graphs.associate { document ->
            val scope = add(Scope(document.graph.title, root))
            val creditor = add(Actor(document.graph.createdBy.name, ActorRole.PERSON, scope))
            val budget = document.graph.envelope.tokens?.takeIf { it > 0 }?.let { tokens ->
                val resource = add(Resource("Tokens", tokens, scope))
                Budget(resource, tokens)
            }
            add(graph(scope, document.copy(creditor = creditor, resource = budget?.resource)))
            document.graph.id to Triple(scope, creditor, budget)
        }
        val entries = LinkedHashMap<String, TaskObligation>()
        tasks.forEach { document ->
            val row = document.metadata
            val group = row.graph?.id?.let(scopes::get)
            if (group == null) {
                require(row.graph == null) { "A legacy task has no graph" }
                add(task(root, document))
                return@forEach
            }
            val (scope, creditor, budget) = group
            val seat = add(Actor(row.graph.seat?.profile ?: row.title, ActorRole.AGENT, scope))
            val grant =
                add(
                    Grants(
                        Store.ENGINE, seat, setOf(Right.WRITE, Right.RESERVE), scope, budgets = listOfNotNull(budget),
                    ),
                )
            val subject = add(Subject(Kind.STATE, row.title, vocabulary, "Task", mark(row), scope))
            val ready = work.store.allocate()
            val delivered = work.store.allocate()
            val commitment = work.store.allocate()
            val entry = TaskObligation(subject, ready, delivered, commitment, creditor, seat, grant, budget?.resource)
            entries[row.id] = entry
            add(task(scope, BoardTaskDocument.from(row, entry, document.archived)))
        }
        val members = tasks.associate { it.metadata.id to it.metadata }
        tasks.forEach { document ->
            val row = document.metadata
            val entry = entries[row.id] ?: return@forEach
            val plan = requireNotNull(row.graph)
            val scope = scopes.getValue(plan.id).first
            val state = plan.state.workState()
            val debtor = entry.seat
            writes[entry.ready] =
                Proposition("${row.id} may start", scope, query = prerequisites(plan, entries, members).query)
            writes[entry.delivered] =
                delivery(row, scope, entry.delivered, entry.subject, entry.creditor)
            writes[entry.commitment] = Commits(
                Terms(debtor, entry.creditor, entry.delivered, entry.ready, lease = setOf(entry.subject), creditorDecides = true),
                entry.grant, entry.creditor, scope, state,
                closedAt = plan.changedAt.takeUnless {
                    state in
                        dev.shibasis.reaktor.work.graph.OPEN
                },
            )
        }
        val transition = Transition(at.sequence + 1, "import-task-graphs", Store.ENGINE, null, emptyList(), now)
        work.store.loadHistory(listOf(JournalEntry(transition, writes.map { (id, value) -> Write(id, value) })))
        work.liveness.rebuild(work.store.snapshot())
    }

    class Prerequisites(val settled: QueryExpr, val required: List<Pair<TaskDependency, QueryExpr>>, val alternatives: List<QueryExpr>) {
        val query: QueryExpr get() = QueryExpr.All(
            listOf(settled) + required.map { it.second } +
                listOfNotNull(QueryExpr.AnyOf(alternatives).takeUnless { alternatives.isEmpty() })
        )
    }

    private val settledStates = setOf(State.DISCHARGED, State.VIOLATED, State.RELEASED, State.CANCELLED, State.DECLINED)
    private val delivered = setOf(State.DISCHARGED)

    fun finished(source: TaskObligation) = QueryExpr.CommitmentState(source.commitment, settledStates)

    fun succeeded(source: TaskObligation) = QueryExpr.AnyOf(
        listOf(
            QueryExpr.CommitmentState(source.commitment, delivered),
            QueryExpr.Decided(source.commitment, Stance.REJECT),
        )
    )

    private fun field(source: TaskObligation, key: String, value: JsonPrimitive) =
        QueryExpr.Rule("field-equals", listOf(source.subject), mapOf("field" to key, "value" to value.toString()))

    fun condition(dependency: TaskDependency, source: TaskObligation?): QueryExpr {
        if (source == null) return QueryExpr.Const(Truth.FAILS)
        val failure = QueryExpr.CommitmentState(source.commitment, setOf(State.VIOLATED))
        fun verdict(mark: String) = QueryExpr.All(listOf(succeeded(source), field(source, "verdict", JsonPrimitive(mark))))
        return when (dependency.condition) {
            TaskCondition.Always -> QueryExpr.AnyOf(listOf(succeeded(source), failure))
            TaskCondition.Succeeded -> succeeded(source)
            TaskCondition.Failed -> failure
            TaskCondition.Pass -> verdict("pass")
            TaskCondition.Repair -> verdict("repair")
            TaskCondition.Accepted -> QueryExpr.All(listOf(succeeded(source), field(source, "accepted", JsonPrimitive(true))))
        }
    }

    fun settled(dependency: TaskDependency, source: TaskObligation?): QueryExpr {
        if (source == null) return QueryExpr.Const(Truth.HOLDS)
        if (dependency.condition != TaskCondition.Accepted) return finished(source)
        return QueryExpr.All(
            listOf(
                finished(source),
                QueryExpr.AnyOf(
                    listOf(
                        QueryExpr.All(
                            listOf(
                                QueryExpr.CommitmentState(source.commitment, settledStates - delivered),
                                QueryExpr.Not(succeeded(source)),
                            )
                        ),
                        field(source, "accepted", JsonPrimitive(true)),
                    )
                )
            )
        )
    }

    fun prerequisites(plan: TaskPlan, entries: Map<String, TaskObligation>, members: Map<String, BoardTask>): Prerequisites {
        if (plan.choices.isNotEmpty()) {
            val panels = plan.choices.values.map { id -> entries[id]?.let(::finished) ?: QueryExpr.Const(Truth.FAILS) }
            return Prerequisites(QueryExpr.Quorum(panels.size, panels), emptyList(), emptyList())
        }
        val deps = plan.dependsOn.filter { members[it.task]?.graph?.kind != TaskKind.Note }
        return Prerequisites(
            QueryExpr.All(deps.map { settled(it, entries[it.task]) }),
            deps.filter { it.required }.map { it to condition(it, entries[it.task]) },
            deps.filterNot { it.required }.map { condition(it, entries[it.task]) },
        )
    }

    fun readiness(
        task: BoardTask, members: Map<String, BoardTask>, refs: Map<String, TaskObligation>, view: View,
        stored: Boolean
    ): TaskGraphRules.Readiness {
        val plan = task.graph ?: return TaskGraphRules.Readiness.Waiting
        if (plan.state != TaskState.Pending || plan.kind == TaskKind.Note) return TaskGraphRules.Readiness.Waiting
        val prerequisites = prerequisites(plan, refs, members)
        val ready = refs[task.id]?.ready
        val verdict = if (stored && ready != null) view.truth(ready) else view.evaluate(prerequisites.query)
        if (verdict == Truth.HOLDS) return TaskGraphRules.Readiness.Ready
        if (view.evaluate(prerequisites.settled) != Truth.HOLDS) return TaskGraphRules.Readiness.Waiting
        val blocked = prerequisites.required.filter { view.evaluate(it.second) != Truth.HOLDS }.map { it.first }
        if (blocked.isEmpty() || TaskChoices.owner(task.id, members) != null) return TaskGraphRules.Readiness.Skip
        return TaskGraphRules.Readiness.Blocked(
            blocked.map {
                "${task.id} requires ${it.task} ${it.condition.name}, but ${it.task} is ${members[it.task]?.graph?.state?.name ?: "missing"}"
            }
        )
    }

    class PrerequisiteView(rows: Collection<BoardTask>) {
        private val refs = LinkedHashMap<String, TaskObligation>()
        private val view: View

        init {
            var slot = 4
            val writes = ArrayList<Write>()
            for (row in rows) {
                val plan = row.graph ?: continue
                val subject = WorkId(slot++)
                val commitment = WorkId(slot++)
                val engine = Store.ENGINE
                val grant = Store.ENGINE_GRANT
                val empty = WorkId(0)
                refs[row.id] = TaskObligation(subject, empty, empty, commitment, engine, engine, grant)
                writes += Write(subject, Subject(Kind.STATE, row.title, vocabulary, "Task", mark(row), ROOT))
                writes +=
                    Write(
                        commitment,
                        Commits(Terms(engine, engine, subject), grant, engine, ROOT, plan.state.workState()),
                    )
            }
            val initial = Store.genesis()
            view = View(
                initial.apply(
                    JournalEntry(
                        Transition(
                            initial.sequence + 1, "project-task-dependencies",
                            Store.ENGINE, null, emptyList(), 0
                        ),
                        writes
                    )
                ),
                0
            )
        }

        fun active(dependency: TaskDependency): Boolean =
            view.evaluate(condition(dependency, refs[dependency.task])) == Truth.HOLDS

        fun settled(dependency: TaskDependency): Boolean =
            view.evaluate(TaskGraphLedger.settled(dependency, refs[dependency.task])) == Truth.HOLDS

        fun readiness(task: BoardTask, members: Map<String, BoardTask>): TaskGraphRules.Readiness =
            TaskGraphLedger.readiness(task, members, refs, view, stored = false)
    }

    fun delivery(row: BoardTask, scope: WorkId, id: WorkId, subject: WorkId, creditor: WorkId) =
        verifiedProposition(row.title, scope, id, EvidencePolicy(creditor, subject, row.id, EvidenceKind.RECEIPT))

    fun mark(row: BoardTask) = buildJsonObject {
        row.graph?.let { plan ->
            put("attempt", plan.attempt)
            (plan.runId ?: plan.run)?.let { put("run", it) }
            plan.outcome?.let { put("outcome", ConductorJson.encodeToJsonElement(TaskOutcome.serializer(), it)) }
        }
        val verdict = row.graph?.outcome?.verdict.orEmpty()
        put("verdict", verdict)
        put("accepted", verdict == "accepted" || row.stage == BoardStage.Done)
    }
}

internal fun TaskState.workState() = when (this) {
    TaskState.Pending -> State.PROPOSED
    TaskState.Running, TaskState.Waiting, TaskState.Limited -> State.ACTIVE
    TaskState.Succeeded -> State.DISCHARGED
    TaskState.Failed -> State.VIOLATED
    TaskState.Skipped -> State.RELEASED
    TaskState.Cancelled -> State.CANCELLED
}
