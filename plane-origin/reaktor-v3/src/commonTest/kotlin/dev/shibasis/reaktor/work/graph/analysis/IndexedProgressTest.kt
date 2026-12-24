@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.analysis

import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.TestRules
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.graphEta
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.typicalMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndexedProgressTest {
    @Test
    fun scopeIndexTracksMovesDuplicatesAndRestoredImages() {
        val project = Project()
        val first = project.engine.add(Scope("work", ROOT), 1).admitted()
        val second = project.engine.add(Scope("work", ROOT), 1).admitted()
        val before = project.snapshot
        assertEquals(first, before.childScope(ROOT, "work"))
        project.engine.write(first, 2) { Scope("moved", ROOT) }.admitted()
        val restored = Snapshot.of(project.snapshot.image())
        assertEquals(first, before.childScope(ROOT, "work"))
        assertEquals(second, restored.childScope(ROOT, "work"))
        assertEquals(first, restored.childScope(ROOT, "moved"))
        assertNull(restored.childScope(first, "work"))
    }

    @Test
    fun estimatesUseTheWholeHistoryButOnlyOpenPartsInsideTheSelectedScope() {
        val project = Project()
        val owner = project.actor("owner")
        val worker = project.actor("worker")
        val (flag, sample) = project.flag("sample")
        owner.agree(Terms(worker.actor, owner.actor, sample, category = "wall"), worker, 1)
        val before = project.snapshot
        assertNull(before.typicalMillis("wall"))
        project.engine.set(flag, true, 11).admitted()
        val part = project.flag("part").second
        val whole = project.flag("whole").second
        project.engine.add(Contributes(part, whole, project.scope), 11).admitted()
        val first = owner.agree(Terms(worker.actor, owner.actor, part, category = "wall"), worker, 11)
        val last = owner.agree(Terms(worker.actor, owner.actor, whole, estimatedMillis = 8), worker, 11)
        val snapshot = Snapshot.of(project.snapshot.image())
        assertNull(before.typicalMillis("wall"))
        assertEquals(10L, snapshot.typicalMillis("wall"))
        val eta = snapshot.graphEta(12, project.scope)
        assertEquals(listOf(first, last), eta.criticalPath)
        assertEquals(16L, eta.critical)
        assertEquals(0, eta.unestimated)
        assertEquals(0, snapshot.graphEta(12, part).open)
    }

    @Test
    fun failedOrAbandonedStagesCannotAdvanceThePublishedSchedule() {
        val project = Project()
        val owner = project.actor("owner")
        val worker = project.actor("worker")
        val terms = Terms(worker.actor, owner.actor, project.flag("job").second, deadline = 10, heartbeat = 5)
        val job = owner.agree(terms, worker, 1)
        val base = project.graph.schedule()
        fun stage() = base.stage(Store(initial = base.snapshot, rules = TestRules, journal = StagedJournal()))
        val abandoned = stage()
        abandoned.liveness.renew(job, 80)
        assertEquals(1L, stage().liveness.lastReport(job))
        abandoned.tick(12)
        assertNull(abandoned.nextDue(12))
        assertEquals(7L, base.nextDue(1))
        val retry = stage()
        assertEquals(7L, retry.nextDue(1))
        assertEquals(State.ACTIVE, project.state(job))
        retry.tick(7)
        assertEquals(11L, retry.schedule().nextDue(7))
        assertFailsWith<IllegalArgumentException> {
            base.stage(Store(initial = retry.store.snapshot(), rules = TestRules))
        }
        assertFailsWith<IllegalArgumentException> { base.stage(Store(initial = base.snapshot)) }
    }

    @Test
    fun lateTiesCompareTheFirstDifferentStepAfterALongSharedPrefix() {
        val ids = (1..1024).map { "step$it" }.toCollection(LinkedHashSet())
        ids.addAll(listOf("z", "a", "last-z", "last-a", "finish"))
        val path = criticalPath(ids, PathOrder.Name, { 1L }) { id ->
            when (id) {
                "step1" -> emptyList()
                "a", "z" -> listOf("step1024")
                "last-z" -> listOf("a")
                "last-a" -> listOf("z")
                "finish" -> listOf("last-a", "last-z")
                else -> listOf("step${id.removePrefix("step").toInt() - 1}")
            }
        }
        assertEquals(listOf("step1024", "a", "last-z", "finish"), path.items.takeLast(4))
    }

    @Test
    fun tiedBranchesRespectEachCallersOrderingAndDetectInactiveCycles() {
        val edges = linkedMapOf("end" to listOf("z", "a"), "z" to listOf("root"), "a" to listOf("root"),
            "root" to emptyList())
        fun path(order: PathOrder) = criticalPath(edges.keys, order, { 1L }, dependencies = edges::getValue)
        assertEquals(listOf("root", "z", "end"), path(PathOrder.Encounter).items)
        assertEquals(listOf("root", "a", "end"), path(PathOrder.Name).items)
        val zero = criticalPath(edges.keys, PathOrder.StepsThenName, { 0L }, dependencies = edges::getValue)
        assertEquals(listOf("root", "a", "end"), zero.items)
        assertFalse(zero.cyclic)
        edges["root"] = listOf("end")
        val cycle = criticalPath(edges.keys, PathOrder.Name, { 1L }, { id, _ -> id != "root" }, edges::getValue)
        assertTrue(cycle.cyclic)
    }
}
