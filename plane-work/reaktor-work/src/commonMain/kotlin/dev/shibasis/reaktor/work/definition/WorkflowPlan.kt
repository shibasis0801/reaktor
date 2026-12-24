package dev.shibasis.reaktor.work.definition

import dev.shibasis.reaktor.graph.Workflow
import dev.shibasis.reaktor.graph.step.InputNode
import dev.shibasis.reaktor.graph.step.Output
import dev.shibasis.reaktor.graph.step.check
import dev.shibasis.reaktor.graph.step.steps
import okio.ByteString.Companion.encodeUtf8

internal class WorkflowPlan(val workflow: Durable<*, *>) {
    val id: String = workflow.workflowId
    val version: Int = workflow.version
    private val definition =
        workflow as? Workflow ?: error("Workflow '${workflow.workflowId}' must be a graph Workflow")
    val nodes: List<Output<*>> = definition.steps()
    val byPath: Map<String, Output<*>> = nodes.associateBy { it.name }
    val handled: Set<String> = nodes.flatMapTo(HashSet()) { node -> node.on.handles.map { it.name } }
    val descriptor: PlanDescriptor
    val digest: String get() = descriptor.shapeDigest

    init {
        require(id.isNotBlank()) { "A workflow needs an id" }
        require(version > 0) { "Workflow '$id' needs a positive version" }
        require(byPath.size == nodes.size) { "Workflow '$id' declares two nodes with one name" }
        require(nodes.filterIsInstance<InputNode<*>>() == listOf(workflow.input)) {
            "Workflow '$id' needs exactly its declared input"
        }
        require(workflow.output in nodes) { "The output of workflow '$id' belongs to another workflow" }
        nodes.firstOrNull { !it.storable }?.let { node ->
            throw IllegalArgumentException(
                "'${node.name}' in workflow '$id' holds a ${node.typeName}, " +
                    "which cannot be stored, so the workflow cannot run durably",
            )
        }
        definition.check(workflow.output)
        val shape = (listOf("reaktor-work-plan-v1", id, workflow.output.name) + nodes.map { it.structure() })
            .joinToString("\n").encodeUtf8().sha256().hex()
        descriptor = PlanDescriptor(id, shape, policyDigest(workflow, nodes))
        require(workflow.stepMigrations.map { it.from }.distinct().size == workflow.stepMigrations.size)
        require((workflow.compatiblePlans + workflow.stepMigrations.map { it.from }).all { it.id == id })
        require(workflow.stepMigrations.all { migration -> migration.renames.values.all { it in byPath } })
    }

    fun node(path: String): Output<*>? = byPath[path]
}
