package dev.shibasis.reaktor.conductor.workspace.taskgraph

import dev.shibasis.reaktor.conductor.workspace.TaskGraphDraft
import dev.shibasis.reaktor.conductor.workspace.TaskGraphOp
import dev.shibasis.reaktor.conductor.workspace.TaskGraphView
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.digest

fun TaskGraphView.definition(): String = digest(AgentWorkspaceJson.encodeToString(TaskGraphDraft.serializer(),
    TaskGraphDraft("", graph.goal, tasks.sortedBy { it.id }.map { task ->
        val plan = requireNotNull(task.graph)
        TaskGraphOp.Add(task.title, task.id, task.intent, task.acceptance, task.scope, plan.kind, plan.seat,
            plan.contract, plan.check, plan.dependsOn, plan.layout, task.parent)
    }, graph.envelope)))
