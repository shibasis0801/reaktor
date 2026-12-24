package dev.shibasis.reaktor.conductor

private const val ReviewRepair = "build-review-repair"

object WorkflowRunbooks {
    fun reviewRepair(builder: RuntimeKind, reviewer: RuntimeKind, checkId: String? = null, subjects: List<String> = emptyList()): WorkflowDefinition {
        val build = AgentSpec(AgentId("builder"), "Builder", builder, "Implement the task in the selected graph and repository. Follow repository instructions.", tools = ToolPolicy(allowWrites = true))
        val review = AgentSpec(AgentId("reviewer"), "Reviewer", reviewer, "Review the exact changes and evidence. Report concrete defects. Request repair when evidence is missing.")
        val first = attempt(false, build.id, review.id, checkId)
        val retry = attempt(true, build.id, review.id, checkId)
        val gate = WorkflowStage("accept", "Review before accepting", instruction = "Inspect the source diff and kernel evidence. Continuing records this workflow gate; candidate acceptance and applying worktrees remain explicit actions.", action = WorkflowAction.Gate)
        val retryOn = listOf(WorkflowEdge("review", "repair", WorkflowCondition.Repair)) +
            listOfNotNull(checkId?.let { WorkflowEdge("check", "repair", WorkflowCondition.Failed) })
        val acceptOn = listOf(first, retry).map { WorkflowEdge(it.stages.last().id, gate.id, WorkflowCondition.Pass) }
        return WorkflowDefinition(ReviewRepair, "Build → review → repair", listOf(build, review),
            first.stages + retry.stages + gate, first.edges + retryOn + retry.edges + acceptOn, subjects)
    }

    private fun attempt(repair: Boolean, build: AgentId, reviewer: AgentId, checkId: String?): Attempt {
        val work = if (repair) WorkflowStage("repair", "Repair once", build, "Fix only the review findings. Preserve unrelated changes.")
            else WorkflowStage("build", "Build", build, "Implement the requested behavior and report graph subjects and changed files.")
        val check = checkId?.let {
            WorkflowStage(if (repair) "recheck" else "check", if (repair) "Verify repair" else "Verify build",
                action = WorkflowAction.Check, checkId = it)
        }
        val review = if (repair) WorkflowStage("rereview", "Review repair", reviewer,
            "Review the repair and its evidence. Pass only if it satisfies the original task. Fail if it still needs work; this runbook allows one repair.",
            contract = WorkflowContract.Decision)
        else WorkflowStage("review", "Independent review", reviewer,
            "Inspect source and upstream check receipts. Return the Decision contract.", contract = WorkflowContract.Decision)
        val stages = listOfNotNull(work, check, review)
        return Attempt(stages, stages.zipWithNext { from, to -> WorkflowEdge(from.id, to.id) })
    }

    internal fun bounded(definition: WorkflowDefinition): Boolean {
        if (definition.id != ReviewRepair || definition.participants.size != 2) return false
        val stages = definition.stages.associateBy(WorkflowStage::id)
        val (build, reviewer) = definition.participants
        val published = reviewRepair(build.runtime, reviewer.runtime, stages["check"]?.checkId)
        return definition.stages == published.stages && definition.edges == published.edges
    }

    private data class Attempt(val stages: List<WorkflowStage>, val edges: List<WorkflowEdge>)
}
