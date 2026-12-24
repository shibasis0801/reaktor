@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanPolicy
import dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchChange
import dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchRequest
import dev.shibasis.reaktor.conductor.workspace.plan.watchPlans
import dev.shibasis.reaktor.conductor.workspace.plan.writePlan
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.graph.WorkspaceTestDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlanWatchTest {
    private val agent = BoardActor(BoardActorKind.Agent, "Worker", session = "claude:worker", principal = "claude:worker")
    private val owner = BoardActor(BoardActorKind.Person, "Owner", principal = "owner")

    private suspend fun WorkspaceGraph.write(thread: String, at: Long, vararg ops: PlanOp, by: BoardActor = agent) =
        writePlan(thread, PlanPatch(ops.toList(), thread), by, snapshot().revision, at,
            policy = PlanPolicy.ContextOwnerOrAdder, contextOwner = owner).also { assertTrue(it.refused.isEmpty()) }

    @Test fun aWatchIgnoresOtherThreadsItemsAndStatusesThenReportsAnExit() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.write("first", 1, PlanOp.Add("Wanted", "wanted"), PlanOp.Add("Other", "other"))
        graph.write("second", 2, PlanOp.Add("Wanted", "wanted"))
        val start = graph.watchPlans(PlanWatchRequest())
        val request = PlanWatchRequest(start.revision, setOf("first"), setOf("wanted"), setOf(PlanStatus.Doing), 100)
        val waiting = async { graph.watchPlans(request) }
        runCurrent()
        graph.write("second", 3, PlanOp.Status("wanted", PlanStatus.Doing))
        graph.write("first", 4, PlanOp.Status("other", PlanStatus.Doing))
        graph.write("first", 5, PlanOp.Update("wanted", detail = "Still to do"))
        runCurrent()
        assertFalse(waiting.isCompleted)
        graph.write("first", 6, PlanOp.Status("wanted", PlanStatus.Doing))
        val entered = waiting.await()
        assertEquals(graph.snapshot().revision, entered.revision)
        assertEquals(listOf(PlanWatchChange("first", "wanted", PlanStatus.Todo, PlanStatus.Doing, 6 + PlanLease.DurationMillis)), entered.changes)
        assertEquals(6 + PlanLease.DurationMillis, entered.nextDue)
        graph.write("first", 7, PlanOp.Status("wanted", PlanStatus.Todo, reason = "Pause"), by = owner)
        val departed = graph.watchPlans(request.copy(after = entered.revision))
        assertEquals(listOf(PlanWatchChange("first", "wanted", PlanStatus.Doing, PlanStatus.Todo)), departed.changes)
        assertEquals(null, departed.nextDue)
    }

    @Test fun aStaleCursorSeesBothPublicationsEvenAfterCheckpointAndReopen() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database, checkpointEvery = 1)
        graph.write("thread", 1, PlanOp.Add("Work", "work"))
        val retired = graph.editInTransaction { _ -> add(Proposition("unused", ROOT, query = QueryExpr.Const(Truth.UNKNOWN))) }
        val base = graph.snapshot().revision
        graph.write("thread", 2, PlanOp.Status("work", PlanStatus.Doing))
        val claim = graph.snapshot().revision
        graph.retire(setOf(retired), 3)
        graph.write("thread", 3, PlanOp.Status("work", PlanStatus.Todo, reason = "Pause"), by = owner)
        graph.scope("unrelated")
        val reopened = WorkspaceGraph.open(database)
        val request = PlanWatchRequest(base, items = setOf("thread#work"), statuses = setOf(PlanStatus.Doing), timeoutMillis = 100)
        val entered = reopened.watchPlans(request)
        assertEquals(claim, entered.revision)
        assertEquals(PlanStatus.Doing, entered.changes.single().status)
        val left = reopened.watchPlans(request.copy(after = entered.revision))
        assertEquals(claim + 2, left.revision)
        assertEquals(PlanStatus.Todo, left.changes.single().status)
        assertFalse(left.reset)
    }

    @Test fun aDeadlineReturnsAnEmptyReplyAtTheLastInspectedRevision() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.write("thread", 1, PlanOp.Add("Work", "work"), PlanOp.Status("work", PlanStatus.Doing))
        val start = graph.watchPlans(PlanWatchRequest(items = setOf("work")))
        assertEquals(1 + PlanLease.DurationMillis, start.nextDue)
        val waiting = async { graph.watchPlans(PlanWatchRequest(start.revision, items = setOf("work"), timeoutMillis = 43)) }
        runCurrent()
        graph.scope("unrelated")
        val end = waiting.await()
        assertEquals(43L, testScheduler.currentTime)
        assertEquals(graph.snapshot().revision, end.revision)
        assertEquals(start.nextDue, end.nextDue)
        assertEquals(emptyList(), end.changes)
        assertTrue(end.timedOut)
        assertFalse(end.reset)
    }
}
