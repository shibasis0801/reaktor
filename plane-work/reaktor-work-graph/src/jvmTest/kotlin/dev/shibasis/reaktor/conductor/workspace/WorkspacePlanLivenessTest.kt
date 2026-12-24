@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchRequest
import dev.shibasis.reaktor.conductor.workspace.plan.watchPlans
import dev.shibasis.reaktor.conductor.workspace.plan.writePlan
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.graph.WorkspaceTestDatabase
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspacePlanLivenessTest {
    @Test fun nativeActivityMovesNextDueAndQuietLapseFreesTheClaimButKeepsTheObligation() = runTest {
        var now = 1_000L
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database, clock = { now })
        val worker = BoardActor(BoardActorKind.Agent, "Worker", session = "codex:worker")
        val authenticated = worker.copy(principal = worker.session)
        val thread = "codex:worker"
        WorkspacePlans(Path.of("plans"), clock = { now }, workGraph = graph).use { plans ->
            val patch = PlanPatch(listOf(PlanOp.Add("Work", "work"), PlanOp.Status("work", PlanStatus.Doing)), "Plan")
            assertTrue(graph.writePlan(thread, patch, worker, graph.snapshot().revision, now).refused.isEmpty())
            val read = graph.readPlans()
            val item = read.items.getValue(thread to "work")
            val initial = plans.watch(PlanWatchRequest())
            assertEquals(now + PlanLease.DurationMillis, initial.nextDue)
            now += 1_000
            assertEquals(0, plans.renewSession(worker))
            assertEquals(0, plans.renewSession(authenticated.copy(session = "codex:other", principal = "codex:other")))
            assertEquals(0, plans.renewSession(authenticated.copy(principal = "codex:other")))
            assertEquals(initial.revision, graph.snapshot().revision)
            assertEquals(1, plans.renewSession(authenticated))
            val renewed = plans.watch(PlanWatchRequest(initial.revision, statuses = setOf(PlanStatus.Doing)))
            assertEquals(initial.revision + 1, renewed.revision)
            assertEquals(now + PlanLease.DurationMillis, renewed.nextDue)
            assertEquals(read.plan(thread)?.revision, graph.readPlans().plan(thread)?.revision)
            assertEquals(worker, graph.readPlans().plan(thread)?.item("work")?.lease?.by)
            assertEquals(0, plans.renewSession(authenticated.copy(principal = "different-principal")))
            val reopened = WorkspaceGraph.open(database, clock = { now })
            assertEquals(renewed.nextDue, reopened.watchPlans(PlanWatchRequest()).nextDue)
            now = assertNotNull(initial.nextDue)
            assertEquals(PlanStatus.Doing, plans.plan(thread)?.item("work")?.status)
            now = assertNotNull(renewed.nextDue)
            assertEquals(0, plans.renewSession(authenticated))
            val expired = assertNotNull(plans.plan(thread)?.item("work"))
            assertEquals(PlanStatus.Todo, expired.status)
            assertNull(expired.lease)
            val after = graph.readPlans()
            assertEquals(item.commitment, after.items.getValue(thread to "work").commitment)
            val owed = after.snapshot[item.commitment] as Commits
            assertEquals(State.PROPOSED, owed.state)
            assertNull(owed.debtor)
            assertNull(after.snapshot.leaseHolder(PlanData.document(after.snapshot, thread)!!.third.entries.getValue("work").subject))
            assertTrue(after.snapshot.transitions().any { it.verb == "heartbeat" && it.commitment == item.commitment })
        }
    }

    @Test fun bootingWorkspacePlansArmsLeaseExpiryWithoutHydratingAllPlans() = runTest {
        val now = 2_000L
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database, clock = { now })
        val worker = BoardActor(BoardActorKind.Agent, "Worker", session = "codex:boot")
        val thread = "codex:boot"
        val patch = PlanPatch(
            listOf(PlanOp.Add("Boot lease", "boot-item"), PlanOp.Status("boot-item", PlanStatus.Doing)),
            "Plan",
        )
        assertTrue(graph.writePlan(thread, patch, worker, graph.snapshot().revision, now).refused.isEmpty())

        WorkspacePlans(Path.of("plans"), clock = { now }, workGraph = graph, timedLeases = true).use { plans ->
            assertFalse(plans.isProjected, "WorkspacePlans boot must schedule expiry without full plan hydration")
            assertEquals(now + PlanLease.DurationMillis, plans.nextLeaseExpiry())
            assertFalse(plans.isProjected, "nextLeaseExpiry must read directly from indexed snapshot facets")
        }
    }
}
