package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspacePlanImportTest {
    private val person = BoardActor(BoardActorKind.Person, "Owner")
    private val worker = BoardActor(BoardActorKind.Agent, "Worker", session = "codex:worker", agent = "agent:codex:worker")
    private val thread = "claude:declaration"
    private val digest = "a".repeat(64)

    @Test fun aLargeDeclarationCreatesOneRevisionAndReplaysByDigest() = fixture { graph, plans, _ ->
        val items = List(115) { PlanOp.Add("Item $it", key = "item-$it") }
        val links = (1..114).map { PlanOp.Connect("item-${it - 1}", "item-$it") } +
            (2..60).map { PlanOp.Connect("item-${it - 2}", "item-$it") }
        val batch = PlanPatch(title = "Declared plan", base = 0, requestId = digest, ops = items + links)
        val empty = graph.snapshot()
        assertFailsWith<IllegalArgumentException> { plans.write(thread, batch, person) }
        assertSame(empty, graph.snapshot())

        val applied = plans.importDeclaration(thread, batch, person)
        assertTrue(applied.refused.isEmpty())
        assertEquals(1L, applied.plan.revision)
        assertEquals(digest, applied.plan.changes.single().requestId)
        assertEquals(115, applied.plan.items.size)
        assertEquals(173, applied.plan.items.sumOf { it.after.size })
        assertEquals(1L, plans.changes.value)

        val latest = plans.write(thread, PlanPatch(message = "New note"), person).plan
        val committed = graph.snapshot()
        assertEquals(latest, plans.importDeclaration(thread, batch, person).plan)
        assertSame(committed, graph.snapshot())
        assertEquals(2L, plans.changes.value)
    }

    @Test fun aNewDigestRequiresTheExactRevisionInsideTheWrite() = fixture { graph, plans, _ ->
        val before = plans.write(thread, PlanPatch(title = "Plan", message = "Started"), person).plan.revision
        val patch = PlanPatch(base = before, requestId = digest, ops = listOf(PlanOp.Add("Later", key = "later")))
        assertEquals(before, graph.readPlans().plan(thread)?.revision)
        val newer = plans.write(thread, PlanPatch(message = "Revised"), person).plan
        val published = graph.snapshot()
        val changes = plans.changes.value
        for (revision in listOf(before, newer.revision + 1)) {
            val refusal = assertFailsWith<IllegalArgumentException> { plans.importDeclaration(thread, patch.copy(base = revision), person) }
            assertContains(refusal.message.orEmpty(), "current plan revision")
        }
        assertEquals(newer, graph.readPlans().plan(thread))
        assertSame(published, graph.snapshot())
        assertEquals(changes, plans.changes.value)
        assertTrue(plans.importDeclaration(thread, patch.copy(base = newer.revision), person).refused.isEmpty())
    }

    @Test fun aLateRefusalDiscardsEverythingIncludingACreatedPlan() = fixture { graph, plans, _ ->
        val batch = PlanPatch(title = "Plan", base = 0, requestId = digest, ops = listOf(
            PlanOp.Add("Start", key = "start"), PlanOp.Add("Finish", key = "finish"),
            PlanOp.Connect("start", "finish"), PlanOp.Connect("finish", "start"),
        ))
        val empty = graph.snapshot()
        val refusal = plans.importDeclaration(thread, batch, person)
        assertEquals(3, refusal.refused.single().op)
        assertTrue(refusal.plan.items.isEmpty())
        assertNull(graph.readPlans().plan(thread))
        assertSame(empty, graph.snapshot())
        assertEquals(0L, plans.changes.value)

        val before = plans.write(thread, PlanPatch(title = "Existing plan", message = "Started"), person).plan
        val at = graph.snapshot()
        val second = plans.importDeclaration(thread, batch.copy(base = before.revision), person)
        assertEquals(3, second.refused.single().op)
        assertEquals(before, second.plan)
        assertSame(at, graph.snapshot())
        assertEquals(1L, plans.changes.value)
        assertTrue(plans.importDeclaration(thread, batch.copy(base = before.revision, ops = batch.ops.dropLast(1)), person).refused.isEmpty())
    }

    @Test fun aBadEnvelopeDoesNotRunAnyOperations() = fixture { graph, plans, _ ->
        val at = graph.snapshot()
        val ops = listOf(PlanOp.Add("First", key = "first"), PlanOp.Add("Second", key = "second")) +
            List(PlanRules.MaxImportOps - 2) { PlanOp.Connect("first", "second") }
        val batch = PlanPatch(title = "Plan", base = 0, requestId = digest, ops = ops)
        assertFailsWith<IllegalArgumentException> { plans.importDeclaration(thread, batch.copy(base = null), person) }
        assertFailsWith<IllegalArgumentException> { plans.importDeclaration(thread, batch.copy(requestId = "not-a-digest"), person) }
        val over = assertFailsWith<IllegalArgumentException> {
            plans.importDeclaration(thread, batch.copy(ops = ops + PlanOp.Add("Extra")), person)
        }
        assertContains(over.message.orEmpty(), "2000 operations")
        assertSame(at, graph.snapshot())
        assertEquals(0L, plans.changes.value)
        assertEquals(listOf("first"), plans.importDeclaration(thread, batch, person).plan.item("second")?.after)
    }

    @Test fun aRefusedImportDoesNotExpireALapsedLease() = fixture { graph, plans, setClock ->
        plans.write(thread, PlanPatch(title = "Plan", ops = listOf(PlanOp.Add("Work", key = "first"))), person)
        val claimed = plans.write(thread, PlanPatch(ops = listOf(PlanOp.Status("first", PlanStatus.Doing))), worker).plan
        val lease = requireNotNull(claimed.item("first")?.lease)
        val at = graph.snapshot()
        setClock(lease.expiresAt + 1)

        val current = requireNotNull(graph.readPlans().plan(thread))
        assertEquals(claimed.revision, current.revision)
        val refusal = plans.importDeclaration(thread, PlanPatch(base = current.revision, requestId = digest,
            ops = listOf(PlanOp.Add("New", key = "new"), PlanOp.Connect("missing", "new"))), person)
        assertEquals(1, refusal.refused.single().op)
        assertSame(at, graph.snapshot())
        assertEquals(PlanStatus.Doing, graph.readPlans().plan(thread)?.item("first")?.status)
        assertEquals(2L, plans.changes.value)
    }

    private fun fixture(run: (WorkspaceGraph, WorkspacePlans, (Long) -> Unit) -> Unit) {
        val directory = Files.createTempDirectory("workspace-plan-import")
        var now = 10L
        try {
            WorkspaceGraphOwner.openWorkspace(directory) { now }.use { owner ->
                WorkspacePlans(directory.resolve("plans"), clock = { now }, workGraph = owner.graph).use { plans ->
                    run(owner.graph, plans) { moment -> now = moment }
                }
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }
}
