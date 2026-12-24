package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.openPlanSnapshot
import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanHistory
import dev.shibasis.reaktor.conductor.workspace.plan.PlanPolicy
import dev.shibasis.reaktor.conductor.workspace.plan.canDecideCompletion
import dev.shibasis.reaktor.conductor.workspace.plan.importPlanHistory
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.graph.WorkspaceTestDatabase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspacePlanCompletionAuthorityTest {
    private val owner = BoardActor(BoardActorKind.Person, "Owner", principal = "owner")
    private val adder = BoardActor(BoardActorKind.Person, "Writer", principal = "writer")
    private val other = adder.copy(principal = "other")

    private suspend fun WorkspaceGraph.importItem(thread: String, actor: BoardActor?, policy: PlanPolicy = PlanPolicy.ContextOwnerOrAdder) {
        val plan = WorkPlan(thread, "Review", createdBy = owner, createdAt = 1, updatedAt = 1, items = listOf(PlanItem("task", "Deliver")))
        val adders = actor?.let { mapOf("task" to it) }.orEmpty()
        importPlanHistory(listOf(PlanHistory(plan, policy, owner, adders)), snapshot().revision, 1)
    }

    @Test fun onlyTheCurrentOwnerAndTheRecordedPrincipalCanDecide() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.importItem("review", adder)
        val read = graph.readPlans()
        assertTrue(read.canDecideCompletion("review", "task", owner, owner))
        assertTrue(read.canDecideCompletion("review", "task", adder.copy(name = "Renamed"), owner))
        assertFalse(read.canDecideCompletion("review", "task", owner, other))
        assertFalse(read.canDecideCompletion("review", "task", other, owner))
        assertFalse(read.canDecideCompletion("review", "task", BoardActor(BoardActorKind.Agent, "Worker", principal = owner.principal), owner))
    }

    @Test fun anUnknownAdderLeavesAuthorityWithTheCurrentOwner() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.importItem("review", null)
        val read = graph.readPlans()
        assertFalse(read.canDecideCompletion("review", "task", adder, owner))
        assertTrue(read.canDecideCompletion("review", "task", owner, owner))
        assertFalse(read.canDecideCompletion("review", "missing", owner, owner))
        assertFalse(read.canDecideCompletion("missing", "task", owner, owner))
    }

    @Test fun aHistoricalNameCannotSelectEitherOfTwoBoundPeople() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.importItem("first", adder)
        graph.importItem("second", other)
        graph.importItem("history", adder.copy(principal = null))
        val read = graph.readPlans()
        assertFalse(read.canDecideCompletion("history", "task", adder, owner))
        assertFalse(read.canDecideCompletion("history", "task", other, owner))
        assertFalse(read.canDecideCompletion("history", "task", adder.copy(principal = null), owner))
        assertTrue(read.canDecideCompletion("history", "task", owner, owner))
    }

    @Test fun theDefaultPolicyDoesNotExposeTheCompletionAction() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.importItem("ordinary", adder, PlanPolicy.Default)
        assertFalse(graph.readPlans().canDecideCompletion("ordinary", "task", owner, owner))
    }

    @Test fun openPlanSnapshotSeedsCheckpointAtPositiveRevisionAndCheckpointsSubsequentEdits() = runTest {
        val initial = WorkspaceGraph.open(WorkspaceTestDatabase())
        initial.importItem("seeded", adder)
        val seededSnapshot = initial.snapshot()
        assertTrue(seededSnapshot.revision > 0)

        val reopened = WorkspaceGraph.openPlanSnapshot(seededSnapshot)
        assertEquals(seededSnapshot.revision, reopened.snapshot().revision)
        reopened.importItem("second", owner)
        assertTrue(reopened.snapshot().revision > seededSnapshot.revision)
        reopened.checkpoint()
        assertTrue(reopened.readPlans().canDecideCompletion("seeded", "task", adder, owner))
    }
}
