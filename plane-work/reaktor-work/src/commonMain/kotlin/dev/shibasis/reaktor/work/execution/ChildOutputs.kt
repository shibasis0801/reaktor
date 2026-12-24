package dev.shibasis.reaktor.work.execution

import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.definition.EachNode
import dev.shibasis.reaktor.work.definition.LoopNode
import dev.shibasis.reaktor.work.definition.Spawns
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.run.ChildRecord
import dev.shibasis.reaktor.work.run.ChildResults
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.store.WorkStore

/** Materialize only at consumption. No child payload is copied into the parent's journal. */
internal suspend fun WorkStore.readResult(record: RunRecord, path: String): String? {
    val step = record.step(path)
    val source = step.childResults ?: return step.result
    return resolve(record, source)
}

private suspend fun WorkStore.resolve(parent: RunRecord, source: ChildResults): String {
    val children = parent.step(source.path).children
    if (!source.aggregate) return readChild(parent, children.last())
    return children.map { readChild(parent, it) }.joinToString(",", "[", "]")
}

private suspend fun WorkStore.readChild(parent: RunRecord, child: ChildRecord): String {
    val path = child.outputPath ?: return checkNotNull(child.result)
    val record = checkNotNull(get(parent.scope, child.id))
    check(record.parent == parent.id && record.state == RunState.Succeeded && record.revision >= child.revision)
    val output = record.step(path)
    check(output.state == StepState.Succeeded && output.effectEpoch == child.outputEpoch)
    return checkNotNull(readResult(record, path))
}

internal suspend fun WorkStore.childOutputs(record: RunRecord, plan: WorkflowPlan): Map<String, String> {
    if (record.cancelRequested || record.state == RunState.Compensating) return emptyMap()
    val needsValues = plan.nodes.any { node ->
        record.step(node.name).state == StepState.Pending && (node is Spawns || node.on.nodes.isNotEmpty())
    }
    val values = mutableMapOf<String, String>()
    for ((path, step) in record.steps) {
        if (step.children.isEmpty() || step.children.any { it.state != RunState.Succeeded }) continue
        if (step.state != StepState.Running && step.childResults == null) continue
        val node = plan.node(path)
        if (needsValues || node is LoopNode<*, *> && step.state == StepState.Running) {
            values[path] = resolve(record, ChildResults(path, node is EachNode<*, *>))
        }
    }
    return values
}
