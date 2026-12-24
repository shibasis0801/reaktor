@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.worklog

import dev.shibasis.reaktor.conductor.CheckOutcome
import dev.shibasis.reaktor.conductor.CheckResult
import dev.shibasis.reaktor.conductor.workspace.BoardStage
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.TaskGraphView
import dev.shibasis.reaktor.conductor.workspace.TaskState
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphRules
import dev.shibasis.reaktor.work.graph.analysis.PathOrder
import dev.shibasis.reaktor.work.graph.analysis.criticalPath
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.worklog.WorkOutcome")
enum class WorkOutcome { Landed, Accepted, Abandoned, Open }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.worklog.WorkScore")
data class WorkScore(
    val startedAt: Long?,
    val endedAt: Long?,
    val wallMillis: Long?,
    val workingMillis: Long?,
    val personWaitMillis: Long?,
    val unknownWaits: Int,
    val turns: Int,
    val personPromptsAfterFirst: Int,
    val toolCalls: Int,
    val failedTools: Int,
    val builds: Int,
    val failedBuilds: Int,
    val tests: Int,
    val failedTests: Int,
    val files: List<String>,
    val added: Int,
    val removed: Int,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val reasoningTokens: Long?,
    val unknownUsageTurns: Int,
    val costUsd: Double?,
    val unknownCostTurns: Int,
    val outcome: WorkOutcome,
    val partial: Boolean,
    val notes: List<String> = emptyList(),
    val cachedInputTokens: Long? = null,
    val freshInputTokens: Long? = null,
    val cacheWriteInputTokens: Long? = null,
    val peakContextTokens: Long? = null,
    val contextWindowTokens: Long? = null,
    val peakContextPercent: Double? = null,
    val estimatedCostUsd: Double? = null,
    val compactions: Int = 0,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.worklog.GraphWorkScore")
data class GraphWorkScore(
    val graph: String,
    val total: WorkScore,
    val tasks: Map<String, WorkScore>,
    val criticalPath: List<String>,
    val criticalPathMillis: Long?,
    val missingTasks: List<String>,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.worklog.PlanWorkScore")
data class PlanWorkScore(
    val thread: String,
    val title: String,
    val revision: Long,
    val total: WorkScore,
    val items: Map<String, WorkScore>,
    val components: Map<String, WorkScore>,
    val criticalPath: List<String>,
    val criticalPathMillis: Long?,
    val missingItems: List<String>,
    val unattributedFiles: List<String> = emptyList(),
)

fun WorkLog.score(task: BoardTask? = null, checks: List<CheckResult> = emptyList(), now: Long? = null): WorkScore {
    val steps = turns.flatMap { it.steps.flatMap(WorkStep::scoredSteps) }
    val intervals = turns.mapNotNull { turn ->
        turn.startedAt?.let { start -> (if (turn.open) now ?: turn.endedAt else turn.endedAt)?.takeIf { it >= start }?.let { start to it } }
    }
    val questions = steps.filterIsInstance<WorkStep.Question>()
    val waits = questions.mapNotNull { question ->
        question.at?.let { start -> (question.answeredAt ?: now?.takeIf { question.status == StepStatus.Running })?.takeIf { it >= start }?.let { start to it } }
    }
    val unknownWaits = questions.size - waits.size
    val start = intervals.minOfOrNull { it.first }
    val end = intervals.maxOfOrNull { it.second }
    val wall = start?.let { end?.minus(it) }
    val active = intervals.unionMillis()
    val waitingInside = if (waits.isEmpty()) 0L else active + waits.unionMillis() - (intervals + waits).unionMillis()
    val timed = intervals.size == turns.size && unknownWaits == 0 && turns.isNotEmpty()
    val tools = steps.filter { it is WorkStep.Command || it is WorkStep.Edit || it is WorkStep.Tool || it is WorkStep.Subagent || it is WorkStep.Question }
    val invocations = invocations(checks, steps)
    val edits = steps.filterIsInstance<WorkStep.Edit>().filter { it.status == StepStatus.Done }
    val build = invocations.filter { BuildCommand.containsMatchIn(it.first) }
    val test = invocations.filter { TestCommand.containsMatchIn(it.first) }
    val cut = steps.any { when (it) { is WorkStep.Edit -> it.cut; is WorkStep.Tool -> it.cut; is WorkStep.Command -> it.cut; else -> false } }
    val peakTurn = turns.mapNotNull { it.usage }.filter { (it.peakContext ?: it.context) != null }
        .maxByOrNull { it.peakContext ?: it.context ?: 0L }
    val peakContext = peakTurn?.let { it.peakContext ?: it.context }
    val contextWindow = peakTurn?.contextWindow ?: turns.mapNotNull { it.usage?.contextWindow }.maxOrNull()
    val peakPercent = if (peakContext != null && contextWindow != null && contextWindow > 0L) {
        (peakContext.toDouble() * 100.0) / contextWindow.toDouble()
    } else null
    val compactions = steps.count { it is WorkStep.Note && it.kind == NoteKind.Compaction }
    return WorkScore(start, end, wall, (active - waitingInside).takeIf { timed }, wall?.minus(active)?.plus(waitingInside)?.takeIf { timed }, unknownWaits,
        turns.size, (turns.count { !it.prompt.isNullOrBlank() } - 1).coerceAtLeast(0), tools.size,
        tools.count { it.status == StepStatus.Failed || it is WorkStep.Command && it.exitCode?.let { code -> code != 0 } == true }, build.size, build.count { it.second }, test.size, test.count { it.second },
        edits.map { it.file }.distinct().sorted(), edits.sumOf { it.added }, edits.sumOf { it.removed },
        turns.mapNotNull { it.usage?.input }.sumOrNull(), turns.mapNotNull { it.usage?.output }.sumOrNull(), turns.mapNotNull { it.usage?.reasoning }.sumOrNull(),
        turns.count { it.usage?.input == null || it.usage.output == null },
        turns.mapNotNull { it.usage?.costUsd }.takeIf { it.isNotEmpty() }?.sum(), turns.count { it.usage?.costUsd == null },
        when { task?.stage == BoardStage.Done -> WorkOutcome.Accepted; task?.graph?.state in setOf(TaskState.Cancelled, TaskState.Skipped) -> WorkOutcome.Abandoned; else -> WorkOutcome.Open },
        earlier || cut || intervals.size != turns.size || turns.isEmpty(),
        buildList {
            if (earlier) add("Only the retained portion of the log was scored.")
            if (steps.any { it is WorkStep.Subagent }) add("Token and cost totals cover the parent turns; native child usage is not attributed separately.")
            if (cut) add("Some recorded steps or diffs were shortened; counts are lower bounds.")
            if (!timed) add("Working and person-wait time need complete turn and question timestamps.")
            if (invocations.isNotEmpty()) add("Build/test counts classify recorded commands; a command may count in both. Matching check receipts replace one shell occurrence.")
            add("Tool counts describe normalized recorded actions, including nested agents and questions; plan updates are excluded. Edit counts describe successful recorded edits, not the final Git diff. A finished turn alone does not prove acceptance or landing.")
        },
        cachedInputTokens = turns.mapNotNull { it.usage?.cached }.sumOrNull(),
        freshInputTokens = turns.mapNotNull { it.usage?.fresh }.sumOrNull(),
        cacheWriteInputTokens = turns.mapNotNull { it.usage?.cacheWrite }.sumOrNull(),
        peakContextTokens = peakContext,
        contextWindowTokens = contextWindow,
        peakContextPercent = peakPercent,
        estimatedCostUsd = turns.mapNotNull { it.usage?.estimatedCostUsd }.takeIf { it.isNotEmpty() }?.sum(),
        compactions = compactions,
    )
}

private fun invocations(checks: List<CheckResult>, steps: List<WorkStep>): List<Pair<String, Boolean>> {
    val receipts = checks.distinctBy {
        it.log?.id ?: "${it.revision}:${it.command}:${it.outcome}:${it.durationMillis}"
    }.map { check ->
        val failed = check.outcome == CheckOutcome.Failed || check.outcome == CheckOutcome.Errored
        check.command.joinToString(" ") to failed
    }
    val remaining = receipts.groupingBy { it.first.trim() }.eachCount().toMutableMap()
    return receipts + steps.filterIsInstance<WorkStep.Command>().mapNotNull { step ->
        val key = step.command.trim()
        val count = remaining[key] ?: 0
        if (count > 0) {
            remaining[key] = count - 1
            null
        } else {
            step.command to (step.status == StepStatus.Failed || step.exitCode?.let { it != 0 } == true)
        }
    }
}

fun TaskGraphView.score(cards: Map<String, WorkScore>): GraphWorkScore {
    val members = tasks.associateBy { it.id }
    val kept = cards.entries.filter { it.key in members }.sortedBy { it.key }.associate { it.toPair() }
    val missing = members.keys.filterNot(kept::containsKey).sorted()
    val scores = kept.values.toList()
    val total = scores.sumScores(missing.isEmpty())
    val active = members.mapValues { (_, task) ->
        task.graph?.dependsOn.orEmpty().filter { it.required || TaskGraphRules.active(it, members[it.task]) }
            .mapTo(HashSet()) { it.task }
    }
    val path = criticalPath(
        members.keys, PathOrder.Name, { kept[it]?.wallMillis ?: 0L },
        included = { id, dependency -> dependency in active.getValue(id) },
    ) { id -> members.getValue(id).graph?.dependsOn.orEmpty().map { it.task } }
    if (path.cyclic) return GraphWorkScore(graph.id, total.copy(partial = true), kept, emptyList(), null, missing)
    val timed = members.isNotEmpty() && missing.isEmpty() && scores.all { it.wallMillis != null && !it.partial }
    return GraphWorkScore(graph.id, total, kept, path.items, path.duration.takeIf { timed }, missing)
}

private class ScoredLeaves(plan: WorkPlan) {
    val ids = plan.leaves().filter { it.status != PlanStatus.Dropped }.mapTo(LinkedHashSet()) { it.id }
    private val descendants = HashMap<String, MutableList<String>>()
    private val prerequisites = HashMap<String, Set<String>>()

    init {
        for (id in ids) {
            var item = plan.item(id)
            val seen = HashSet<String>()
            val after = LinkedHashSet<String>()
            while (item != null && seen.add(item.id)) {
                if (item.id != id) descendants.getOrPut(item.id) { ArrayList() }.add(id)
                after.addAll(item.after)
                item = item.parent?.let(plan::item)
            }
            prerequisites[id] = after
        }
    }

    fun under(id: String): List<String> = if (id in ids) listOf(id) else descendants[id].orEmpty()

    fun inputs(id: String): List<String> =
        prerequisites.getValue(id).flatMap(::under).filter { it != id }.distinct()
}

fun WorkPlan.score(cards: Map<String, WorkScore>, unattributedFiles: List<String> = emptyList()): PlanWorkScore {
    val components = components()
    val componentIds = components.mapTo(HashSet()) { it.id }
    val leaves = ScoredLeaves(this)
    val leafIds = leaves.ids
    val keptLeaves = cards.entries.filter { it.key in leafIds || (item(it.key) != null && it.key !in componentIds) }
        .sortedBy { it.key }.associate { it.toPair() }
    val missing = leafIds.filterNot(keptLeaves::containsKey).sorted()
    val componentScores = components.mapNotNull { comp ->
        val descendantLeaves = leaves.under(comp.id)
        val childCards = descendantLeaves.mapNotNull(keptLeaves::get)
        when {
            childCards.isNotEmpty() -> comp.id to childCards.sumScores(complete = childCards.size == descendantLeaves.size)
            cards[comp.id] != null -> comp.id to cards.getValue(comp.id)
            else -> null
        }
    }.sortedBy { it.first }.toMap()
    val unattributedSorted = unattributedFiles.distinct().sorted()
    val baseTotal = keptLeaves.values.toList().sumScores(complete = missing.isEmpty() && unattributedSorted.isEmpty())
    val total = if (unattributedSorted.isEmpty()) baseTotal else baseTotal.copy(
        partial = true,
        notes = (baseTotal.notes + (
            "Session edits outside recorded item claim windows: " + unattributedSorted.joinToString(", ") + "."
        )).distinct(),
    )
    val path = criticalPath(leafIds, PathOrder.StepsThenName, { keptLeaves[it]?.wallMillis ?: 0L },
        dependencies = leaves::inputs)
    val timed = !path.cyclic && missing.isEmpty() && keptLeaves.isNotEmpty() &&
        keptLeaves.values.all { it.wallMillis != null && !it.partial }
    return PlanWorkScore(
        thread = thread,
        title = title,
        revision = revision,
        total = if (path.cyclic) total.copy(partial = true) else total,
        items = keptLeaves,
        components = componentScores,
        criticalPath = if (path.cyclic) emptyList() else path.items,
        criticalPathMillis = path.duration.takeIf { timed },
        missingItems = missing,
        unattributedFiles = unattributedSorted,
    )
}

fun List<WorkScore>.sumScores(complete: Boolean = true): WorkScore {
    val scores = this
    val start = scores.mapNotNull { it.startedAt }.minOrNull()
    val end = scores.mapNotNull { it.endedAt }.maxOrNull()
    val peakCard = scores.filter { it.peakContextTokens != null }.maxByOrNull { it.peakContextTokens ?: 0L }
    val peakContext = peakCard?.peakContextTokens
    val contextWindow = peakCard?.contextWindowTokens ?: scores.mapNotNull { it.contextWindowTokens }.maxOrNull()
    val peakPercent = scores.mapNotNull { it.peakContextPercent }.maxOrNull()
        ?: if (peakContext != null && contextWindow != null && contextWindow > 0L) (peakContext.toDouble() * 100.0) / contextWindow.toDouble() else null
    return WorkScore(start, end, start?.let { end?.minus(it) }, scores.mapNotNull { it.workingMillis }.sumOrNull()?.takeIf { complete && scores.all { it.workingMillis != null } }, scores.mapNotNull { it.personWaitMillis }.sumOrNull()?.takeIf { complete && scores.all { it.personWaitMillis != null } },
        scores.sumOf { it.unknownWaits }, scores.sumOf { it.turns }, scores.sumOf { it.personPromptsAfterFirst }, scores.sumOf { it.toolCalls }, scores.sumOf { it.failedTools },
        scores.sumOf { it.builds }, scores.sumOf { it.failedBuilds }, scores.sumOf { it.tests }, scores.sumOf { it.failedTests }, scores.flatMap { it.files }.distinct().sorted(),
        scores.sumOf { it.added }, scores.sumOf { it.removed }, scores.mapNotNull { it.inputTokens }.sumOrNull(), scores.mapNotNull { it.outputTokens }.sumOrNull(),
        scores.mapNotNull { it.reasoningTokens }.sumOrNull(), scores.sumOf { it.unknownUsageTurns }, scores.mapNotNull { it.costUsd }.takeIf { it.isNotEmpty() }?.sum(),
        scores.sumOf { it.unknownCostTurns }, when {
            complete && scores.isNotEmpty() && scores.all { it.outcome == WorkOutcome.Landed } -> WorkOutcome.Landed
            complete && scores.isNotEmpty() && scores.all { it.outcome == WorkOutcome.Accepted || it.outcome == WorkOutcome.Landed } -> WorkOutcome.Accepted
            complete && scores.isNotEmpty() && scores.all { it.outcome == WorkOutcome.Abandoned } -> WorkOutcome.Abandoned
            else -> WorkOutcome.Open
        }, !complete || scores.any { it.partial }, (scores.flatMap { it.notes } + "Working time, tokens, cost and edit events are summed; wall time spans the observed sessions. Unknown metrics remain incomplete.").distinct(),
        cachedInputTokens = scores.mapNotNull { it.cachedInputTokens }.sumOrNull(),
        freshInputTokens = scores.mapNotNull { it.freshInputTokens }.sumOrNull(),
        cacheWriteInputTokens = scores.mapNotNull { it.cacheWriteInputTokens }.sumOrNull(),
        peakContextTokens = peakContext,
        contextWindowTokens = contextWindow,
        peakContextPercent = peakPercent,
        estimatedCostUsd = scores.mapNotNull { it.estimatedCostUsd }.takeIf { it.isNotEmpty() }?.sum(),
        compactions = scores.sumOf { it.compactions },
    )
}

private fun WorkStep.scoredSteps(): List<WorkStep> = listOf(this) + if (this is WorkStep.Subagent) steps.flatMap(WorkStep::scoredSteps) else emptyList()

private fun List<Long>.sumOrNull(): Long? = takeIf { it.isNotEmpty() }?.sum()

private fun List<Pair<Long, Long>>.unionMillis(): Long {
    var end: Long? = null
    return sortedBy { it.first }.sumOf { (start, finish) ->
        val added = (finish - maxOf(start, end ?: start)).coerceAtLeast(0)
        end = maxOf(end ?: finish, finish)
        added
    }
}

private val BuildCommand = Regex("(?:^|[\\s/])(?:gradlew?|mvn|ninja|make)(?:\\s|$)|(?:cargo|npm|pnpm|yarn)\\s+(?:run\\s+)?build(?:\\s|$)", RegexOption.IGNORE_CASE)
private val TestCommand = Regex("(?:^|[\\s:/])(?:[\\w-]*test[\\w-]*|check|hangarFlows|maestro|vitest|jest)(?:[\\s:]|$)", RegexOption.IGNORE_CASE)
