package dev.shibasis.reaktor.conductor.workspace.execution

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.worklog.PlanItem
import dev.shibasis.reaktor.conductor.worklog.PlanState
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.TaskKind
import dev.shibasis.reaktor.conductor.workspace.board.AgentArtifactPage
import dev.shibasis.reaktor.conductor.workspace.board.AgentTaskEvidence
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskWorkSummary
import kotlinx.serialization.json.*

object TaskSummaries {
    fun plan(item: AgentActivityItem): List<PlanItem> {
        if (item.parentId != null || item.status in listOf(ActivityStatus.Failed, ActivityStatus.Interrupted) ||
            (item.kind != ActivityKind.Plan && item.title !in listOf("TodoWrite", "update_plan", "mcp__ccd_turn__update_plan"))) return emptyList()
        return listOfNotNull(item.input, item.output).firstNotNullOfOrNull { text ->
            val json = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            val items = json as? JsonArray ?: (json as? JsonObject)?.let { value ->
                (value["plan"] ?: value["todos"] ?: value["items"]) as? JsonArray
            }
            items?.mapNotNull { value ->
                val entry = value as? JsonObject ?: return@mapNotNull null
                fun string(key: String) = (entry[key] as? JsonPrimitive)?.contentOrNull
                val label = string("step") ?: string("content") ?: string("text") ?: return@mapNotNull null
                val state = when (string("status")) {
                    "completed", "done" -> PlanState.Done
                    "in_progress", "active" -> PlanState.Active
                    "pending" -> PlanState.Pending
                    else -> if ((entry["completed"] as? JsonPrimitive)?.booleanOrNull == true) PlanState.Done else PlanState.Pending
                }
                PlanItem(label.take(500), state)
            }?.takeIf { it.isNotEmpty() }?.take(100)
        }.orEmpty()
    }

    fun of(task: BoardTask, evidence: AgentTaskEvidence, activity: AgentActivityRecord? = null, diff: AgentArtifactPage? = null): TaskWorkSummary? {
        val taskPlan = task.graph ?: return null
        if (taskPlan.kind !in setOf(TaskKind.Agent, TaskKind.Merge) || taskPlan.attempt == 0) return null
        require(evidence.taskId == task.id)
        val outcome = taskPlan.outcome?.takeIf { it.attempt == taskPlan.attempt }
        val candidate = outcome?.candidateId?.let { id -> evidence.candidates.firstOrNull { it.id == id } }
        val recordedPlan = activity?.takeIf { it.runId == taskPlan.runId }?.item
        val checks = evidence.checks.filter { candidate != null && it.candidateId == candidate.id && it.result.revision == candidate.id }
            .groupBy { it.id }.values.map { it.last() }.sortedBy { it.result.command.joinToString(" ") }
        val page = diff?.takeIf { candidate?.diff?.id == it.ref.id && it.offset == 0L }
        var inHunk = false
        var added = 0
        var removed = 0
        page?.text?.lineSequence()?.forEach { line ->
            when {
                line.startsWith("diff ") -> inHunk = false
                line.startsWith("@@ ") -> inHunk = true
                inHunk && line.startsWith("+") -> added++
                inHunk && line.startsWith("-") -> removed++
            }
        }
        val partial = page?.truncated == true || page?.nextOffset != null || candidate?.complete == false ||
            page?.text?.contains("Binary files ") == true || page?.text?.contains("GIT binary patch") == true
        return TaskWorkSummary(taskPlan.attempt, candidate?.id, recordedPlan?.let(::plan).orEmpty(),
            candidate?.changedFiles.orEmpty(), page?.let { added }, page?.let { removed }, checks,
            evidence.findings.filter { candidate != null && it.candidateId == candidate.id && it.resolvedByCandidate != candidate.id },
            evidence.requiredChecks.filter { required -> checks.none { it.id == required } },
            buildList {
                outcome?.unverified.orEmpty().forEach { add("Unverified (agent reported): $it") }
                if (candidate == null) add("No candidate recorded for this attempt")
                if (page == null) add("Candidate diff unavailable; line counts unknown")
                if (partial) add("Partial diff; line counts cover only the recorded text")
                if (recordedPlan?.detailTruncated == true || recordedPlan?.let { plan(it).size >= 100 } == true) add("Native plan may be partial")
                if (checks.isEmpty()) add("No exact-candidate check receipts")
            })
    }
}
