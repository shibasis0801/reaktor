@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.plan.PlanLedger
import dev.shibasis.reaktor.conductor.workspace.plan.toGraphShape
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkGraph
import kotlin.test.*

class PlanGraphPreparationTest {
    @Test fun aStaticPlanCaptureDoesNotStartADependencyContainer() {
        val plan = WorkPlan("plan:preparation", "Preparation", items = listOf(PlanItem("first", "First"),
            PlanItem("second", "Second", after = listOf("first"))),
            createdBy = BoardActor(BoardActorKind.Person, "Fixture"), createdAt = 1, updatedAt = 1)
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(plan), 1)
        val at = graph.store.snapshot()
        val shape = at.toGraphShape(setOf(plan.thread), code = false)
        assertEquals(2, shape.nodes.size)
        assertEquals(1, shape.wires.size)
        assertTrue(shape.nodes.all { it.ports.isNotEmpty() })
        assertEquals(at.toGraphShape(setOf(plan.thread), code = false), shape)
        assertSame(at, graph.store.snapshot())
    }
}
