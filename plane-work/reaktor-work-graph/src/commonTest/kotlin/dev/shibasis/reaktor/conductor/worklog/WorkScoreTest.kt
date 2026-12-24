package dev.shibasis.reaktor.conductor.worklog

import dev.shibasis.reaktor.conductor.ArtifactRef
import dev.shibasis.reaktor.conductor.CheckOutcome
import dev.shibasis.reaktor.conductor.CheckResult
import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardStage
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.TaskDependency
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.TaskGraphView
import dev.shibasis.reaktor.conductor.workspace.TaskPlan
import dev.shibasis.reaktor.conductor.workspace.TaskState
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkScoreTest {
    private val actor = BoardActor(BoardActorKind.Person, "Owner")

    @Test fun overlappingQuestionsAndIdleGapsAreCountedOnce() {
        val log = WorkLog(listOf(
            WorkTurn("1", "Build", 0, 100, listOf(
                WorkStep.Question("q1", 20, "Which?", "A", StepStatus.Done, 60),
                WorkStep.Question("q2", 30, "Confirm?", "Yes", StepStatus.Done, 70),
            ), WorkUsage(input = 100, output = 10, costUsd = 0.01)),
            WorkTurn("2", "Continue", 200, 250, emptyList(), WorkUsage(input = 200, output = 20, costUsd = 0.02)),
        ))
        val score = log.score()
        assertEquals(250L, score.wallMillis)
        assertEquals(100L, score.workingMillis)
        assertEquals(150L, score.personWaitMillis)
        assertEquals(0, score.unknownWaits)
        assertEquals(2, score.turns)
        assertEquals(1, score.personPromptsAfterFirst)
        assertEquals(2, score.toolCalls)
        assertEquals(300L, score.inputTokens)
        assertEquals(30L, score.outputTokens)
        assertNull(score.reasoningTokens)
        assertEquals(0.03, score.costUsd)
        assertEquals(0, score.unknownUsageTurns)
        assertEquals(0, score.unknownCostTurns)
        assertFalse(score.partial)
        assertEquals(WorkOutcome.Open, score.outcome)
    }

    @Test fun receiptsReplaceOneMatchingCommandAndRepeatedRunsRemainDistinct() {
        val command = "./gradlew :app:test"
        val log = WorkLog(listOf(WorkTurn("1", "Test", 0, 50, listOf(
            WorkStep.Command("c1", 1, command, exitCode = 1, status = StepStatus.Done),
            WorkStep.Command("c2", 2, command, exitCode = 0, status = StepStatus.Done),
            WorkStep.Command("c3", 3, "pnpm build", status = StepStatus.Failed),
            WorkStep.Subagent("a", 4, "Review", steps = listOf(WorkStep.Tool("t", 5, ToolKind.Read, "Read", status = StepStatus.Failed)), status = StepStatus.Done),
            WorkStep.Plan("p", 6, emptyList()),
        ))))
        val receipt = CheckResult(listOf("./gradlew", ":app:test"), CheckOutcome.Failed, log = ArtifactRef("r1", 10))
        val score = log.score(checks = listOf(receipt, receipt))
        assertEquals(3, score.builds)
        assertEquals(2, score.failedBuilds)
        assertEquals(2, score.tests)
        assertEquals(1, score.failedTests)
        assertEquals(5, score.toolCalls)
        assertEquals(3, score.failedTools)
        assertNull(score.inputTokens)
        assertNull(score.costUsd)
        assertEquals(1, score.unknownUsageTurns)
    }

    @Test fun incompleteWaitsAndOldUsageRemainUnknown() {
        val usage = ConductorJson.decodeFromString(WorkUsage.serializer(), """{"context":1000,"output":10}""")
        assertNull(usage.input)
        assertNull(usage.costUsd)
        val score = WorkLog(listOf(WorkTurn("1", "Choose", 0, 100, listOf(
            WorkStep.Question("q", 10, "Which?", "A", StepStatus.Done),
        ), usage)), earlier = true).score()
        assertEquals(100L, score.wallMillis)
        assertNull(score.workingMillis)
        assertNull(score.personWaitMillis)
        assertEquals(1, score.unknownWaits)
        assertEquals(1, score.unknownUsageTurns)
        assertEquals(10L, score.outputTokens)
        assertTrue(score.partial)
    }

    @Test fun liveTurnsUseTheReadTimeAndCompletionDoesNotProveLanding() {
        val log = WorkLog(listOf(WorkTurn("1", "Build", 100, 120, listOf(
            WorkStep.Question("q", 150, "Approve?"),
        ), open = true)))
        assertEquals(100L, log.score(now = 200).wallMillis)
        assertEquals(50L, log.score(now = 200).personWaitMillis)
        assertEquals(WorkOutcome.Accepted, log.score(task("T1").copy(stage = BoardStage.Done), now = 200).outcome)
        assertEquals(WorkOutcome.Abandoned, log.score(task("T1", state = TaskState.Cancelled), now = 200).outcome)
        assertEquals(WorkOutcome.Open, log.score(now = 200).outcome)
    }

    @Test fun graphSumsWorkButUsesTheLongestDependencyChain() {
        val tasks = listOf(task("T1"), task("T2", "T1"), task("T3", "T1"), task("T4", "T2", "T3"))
        val cards = mapOf("T1" to card(0, 10), "T2" to card(10, 30), "T3" to card(10, 40), "T4" to card(40, 45))
        val score = graph(tasks).score(cards)
        assertEquals(listOf("T1", "T3", "T4"), score.criticalPath)
        assertEquals(45L, score.criticalPathMillis)
        assertEquals(45L, score.total.wallMillis)
        assertEquals(65L, score.total.workingMillis)
        assertEquals(0L, score.total.personWaitMillis)
        assertEquals(4, score.total.turns)
        assertEquals(400L, score.total.inputTokens)
        assertEquals(40L, score.total.outputTokens)
        assertEquals(0.04, score.total.costUsd)
        assertEquals(WorkOutcome.Open, score.total.outcome)
        assertFalse(score.total.partial)
    }

    @Test fun missingOrUntimedTasksNeverProduceCompleteTotalsOrCriticalPaths() {
        val tasks = listOf(task("T1"), task("T2", "T1"))
        val missing = graph(tasks).score(mapOf("T1" to card(0, 10).copy(outcome = WorkOutcome.Accepted)))
        assertEquals(listOf("T2"), missing.missingTasks)
        assertTrue(missing.total.partial)
        assertNull(missing.criticalPathMillis)
        assertNull(missing.total.workingMillis)
        assertEquals(WorkOutcome.Open, missing.total.outcome)
        val unknown = graph(tasks).score(mapOf("T1" to card(0, 10), "T2" to card(10, 20).copy(workingMillis = null, personWaitMillis = null)))
        assertNull(unknown.total.workingMillis)
        assertNull(unknown.total.personWaitMillis)
        val cyclic = graph(listOf(task("T1", "T2"), task("T2", "T1"))).score(emptyMap())
        assertNull(cyclic.criticalPathMillis)
        assertTrue(cyclic.criticalPath.isEmpty())
    }

    @Test
    fun zeroDurationScoresKeepPlanDepthAndGraphNameTieBreaks() {
        val items = listOf(PlanItem("b", "Second", after = listOf("a")), PlanItem("a", "First"))
        val plan = WorkPlan("thread", "Tie", items = items, createdBy = actor, createdAt = 0, updatedAt = 0)
        val cards = items.associate { it.id to card(0, 0) }
        assertEquals(listOf("a", "b"), plan.score(cards).criticalPath)
        assertEquals(listOf("a"), graph(listOf(task("b", "a"), task("a"))).score(cards).criticalPath)
        val cycle = plan.copy(items = items.take(1) + items.last().copy(after = listOf("b"))).score(cards)
        assertTrue(cycle.total.partial)
        assertTrue(cycle.criticalPath.isEmpty())
        assertNull(cycle.criticalPathMillis)
    }

    @Test
    fun aWaitSpanningOverlappingTurnsOnlyCountsTimeInsideTheirUnion() {
        val question = WorkStep.Question("q", 5, "Proceed?", "Yes", StepStatus.Done, 45)
        val score = WorkLog(listOf(
            WorkTurn("1", "Start", 0, 15, listOf(question)),
            WorkTurn("2", "Overlap", 10, 20, emptyList()),
            WorkTurn("3", "Finish", 40, 50, emptyList()),
        )).score()
        assertEquals(10L, score.workingMillis)
        assertEquals(40L, score.personWaitMillis)
    }

    private fun card(start: Long, end: Long) = WorkLog(listOf(WorkTurn("t", "Work", start, end, emptyList(), WorkUsage(input = 100, output = 10, costUsd = 0.01)))).score()

    private fun task(id: String, vararg dependencies: String, state: TaskState = TaskState.Succeeded) = BoardTask(id, id, createdBy = actor, createdAt = 0, updatedAt = 0, stageChangedAt = 0,
        graph = TaskPlan("G1", dependsOn = dependencies.map(::TaskDependency), state = state))

    @Test fun planScoreRollsUpComponentsCriticalPathAndUnattributedEdits() {
        val plan = dev.shibasis.reaktor.conductor.workspace.WorkPlan(
            thread = "agy:p1",
            title = "Telemetry",
            revision = 3,
            items = listOf(
                dev.shibasis.reaktor.conductor.workspace.PlanItem(id = "c1", title = "Core", kind = dev.shibasis.reaktor.conductor.workspace.PlanKind.Component),
                dev.shibasis.reaktor.conductor.workspace.PlanItem(id = "t1", title = "Hierarchy", parent = "c1", status = dev.shibasis.reaktor.conductor.workspace.PlanStatus.Done),
                dev.shibasis.reaktor.conductor.workspace.PlanItem(id = "t2", title = "Scanner", parent = "c1", after = listOf("t1"), status = dev.shibasis.reaktor.conductor.workspace.PlanStatus.Done),
                dev.shibasis.reaktor.conductor.workspace.PlanItem(id = "c2", title = "UI", kind = dev.shibasis.reaktor.conductor.workspace.PlanKind.Component, after = listOf("c1")),
                dev.shibasis.reaktor.conductor.workspace.PlanItem(id = "t3", title = "Scorecard", parent = "c2", status = dev.shibasis.reaktor.conductor.workspace.PlanStatus.Done),
            ),
            createdBy = actor,
            createdAt = 0,
            updatedAt = 0,
        )
        val cards = mapOf(
            "t1" to WorkLog(listOf(WorkTurn("1", "A", 0, 10, emptyList(), WorkUsage(input = 1000, cached = 800, fresh = 200, output = 50, peakContext = 1000, contextWindow = 10000, estimatedCostUsd = 0.01)))).score(),
            "t2" to WorkLog(listOf(WorkTurn("2", "B", 10, 35, emptyList(), WorkUsage(input = 2000, cached = 1500, fresh = 500, output = 80, peakContext = 2500, contextWindow = 10000, estimatedCostUsd = 0.02)))).score(),
            "t3" to WorkLog(listOf(WorkTurn("3", "C", 35, 50, emptyList(), WorkUsage(input = 500, cached = 400, fresh = 100, output = 20, peakContext = 1500, contextWindow = 10000, estimatedCostUsd = 0.005)))).score(),
        )
        val clean = plan.score(cards)
        assertEquals(listOf("t1", "t2", "t3"), clean.criticalPath)
        assertEquals(50L, clean.criticalPathMillis)
        assertEquals(3_000L, clean.components.getValue("c1").inputTokens)
        assertEquals(2_300L, clean.components.getValue("c1").cachedInputTokens)
        assertEquals(25.0, clean.total.peakContextPercent)
        assertFalse(clean.total.partial)

        val dirty = plan.score(cards, unattributedFiles = listOf("Leak.kt"))
        assertTrue(dirty.total.partial)
        assertEquals(listOf("Leak.kt"), dirty.unattributedFiles)
    }

    private fun graph(tasks: List<BoardTask>) = TaskGraphView(TaskGraph("G1", "Plan", createdBy = actor, createdAt = 0, updatedAt = 0), tasks)
}
