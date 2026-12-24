package dev.shibasis.reaktor.conductor.workspace.taskgraph

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.work.graph.Snapshot

internal fun Snapshot.toTaskGraphShape(id: String): GraphShape {
    val graph = TaskGraphLedger.graphs(this).firstOrNull { it.third.graph.id == id && !it.third.archived }
        ?.third?.graph ?: error("$id is not a task graph on this board")
    val root = "taskgraph/$id"
    val tasks = TaskGraphLedger.tasks(this).map { it.third }
        .filter { !it.archived && it.metadata.graph?.id == id }.map { it.project(this) }.sortedBy { it.number }.toList()
    val listed = tasks.mapTo(HashSet()) { it.id }
    val wires = tasks.flatMap { task ->
        task.graph?.dependsOn.orEmpty().filter { it.task in listed }.map { dependency ->
            WireShape("$root/${task.id}", dependency.task, "$root/${dependency.task}", "outcome", "TaskOutcomes",
                condition = dependency.condition.name)
        }
    }
    val incoming = wires.groupingBy { it.provider }.eachCount()
    val outgoing = wires.groupBy { it.consumer }
    val coordinator = NodeShape("$root/coordinator", root, "Task coordinator", "TaskCoordinator", NodeKind.Actor,
        attributes = buildMap {
            put("role", "coordinator")
            put("graph", graph.id)
            put("title", graph.title)
            put("status", graph.status.name)
            put("revision", graph.revision.toString())
            put("tokens", graph.tokensUsed.toString())
            graph.envelope.tokens?.let { put("budget", it.toString()) }
            graph.reason?.let { put("reason", it) }
        })
    val nodes = tasks.map { task ->
        val key = "$root/${task.id}"
        val plan = requireNotNull(task.graph)
        val count = incoming[key] ?: 0
        val ports = listOf(PortShape("outcome", "TaskOutcomes", true,
            if (count > 0) PortWiring.Connected else PortWiring.Unused, count)) +
            outgoing[key].orEmpty().map { PortShape(it.consumerPort, it.type, false, PortWiring.Connected, 1) }
        NodeShape(key, root, task.title, "TaskActor", NodeKind.Actor, ports = ports, attributes = buildMap {
            put("task", task.id)
            put("title", task.title)
            put("kind", plan.kind.name)
            put("status", plan.state.name)
            put("attempt", plan.attempt.toString())
            plan.seat?.let { put("agent", it.describe()) }
            plan.run?.let { put("run", it) }
            plan.outcome?.verdict?.let { put("verdict", it) }
            plan.note?.let { put("note", it.take(300)) }
        })
    }
    return GraphShape(listOf(ScopeShape(root, "Task graph $id")), listOf(coordinator) + nodes, wires, emptyList())
}
