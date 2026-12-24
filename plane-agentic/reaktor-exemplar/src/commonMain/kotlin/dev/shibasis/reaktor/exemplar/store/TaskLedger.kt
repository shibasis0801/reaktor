package dev.shibasis.reaktor.exemplar.store

import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.provides
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.fragment
import dev.shibasis.reaktor.state.law
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.WorkId

/**
 * Demonstrates `reaktor-state` in **Owns mode**: [TaskLifecycle.law] enforces legal task phase
 * transitions directly inside the V3 [Store] admission gate.
 */
class TaskLedger {
    val store: Store = Store(
        laws = listOf(TaskLifecycle.law(stateOf = ::phaseOf)),
    )

    val workspaceScope: WorkId
    val machineScope: WorkId

    init {
        workspaceScope = store.allocate()
        val machineFragment = TaskLifecycle.fragment(workspaceScope, store::allocate)
        machineScope = machineFragment.machine

        val bootstrapWrites = LinkedHashMap<WorkId, Element>()
        bootstrapWrites[workspaceScope] = Scope("exemplar-workspace", ROOT)
        bootstrapWrites.putAll(machineFragment.toWriteMap())

        val outcome = store.submit(
            Submission(
                actor = Store.ENGINE,
                grant = Store.ENGINE_GRANT,
                now = 0L,
                change = { Patch("bootstrap", bootstrapWrites) },
            ),
        )
        check(outcome is Outcome.Admitted) { "Failed to bootstrap TaskLedger: $outcome" }
    }

    fun registerTask(initialPhase: TaskPhase = TaskPhase.Backlog, now: Long): Pair<WorkId, Outcome> {
        val id = store.allocate()
        val outcome = store.submit(
            Submission(
                actor = Store.ENGINE,
                grant = Store.ENGINE_GRANT,
                now = now,
                change = {
                    val subject = Subject(
                        kind = Kind.STATE,
                        name = initialPhase.name,
                        vocabulary = Files,
                        level = "Subject",
                        extent = null,
                        scope = workspaceScope,
                    )
                    Patch("register", mapOf(id to subject))
                },
            ),
        )
        return id to outcome
    }

    fun applyMove(
        taskId: WorkId,
        move: Move<TaskPhase>,
        target: TaskPhase,
        now: Long,
    ): Outcome = store.submit(
        Submission(
            actor = Store.ENGINE,
            grant = Store.ENGINE_GRANT,
            now = now,
            change = { view ->
                val current = view.get<Subject>(taskId)
                Patch(move.name, mapOf(taskId to current.copy(name = target.name)))
            },
        ),
    )

    fun phase(taskId: WorkId): TaskPhase? = store.snapshot()[taskId]?.let(::phaseOf)

    private fun phaseOf(element: Element): TaskPhase? {
        val subject = element as? Subject ?: return null
        if (subject.kind != Kind.STATE) return null
        return TaskPhase.entries.firstOrNull { it.name == subject.name }
    }
}

class TaskLedgerNode(graph: Graph) : BasicNode(graph) {
    override val kind: NodeKind = NodeKind.Store
    override val label: String = "task-ledger"

    val ledger: TaskLedger = TaskLedger()
    val port by provides(ledger)
}
