package dev.shibasis.reaktor.work.definition

import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.step.InputNode
import dev.shibasis.reaktor.graph.step.Output

interface Durable<I : Any, O : Any> {
    val workflowId: String
    /** Increasing revision used to choose the current definition among installed versions of this workflow. */
    val version: Int get() = 1
    val childGraph: Graph
    val input: InputNode<I>
    val output: Output<O>
    val requirement: AuthRequirement get() = AuthRequirement()
    val operatorRetry: AuthRequirement? get() = null
    val policyVersion: String get() = ""
    val compatiblePlans: Set<PlanDescriptor> get() = emptySet()
    val stepMigrations: List<StepMigration> get() = emptyList()
}
