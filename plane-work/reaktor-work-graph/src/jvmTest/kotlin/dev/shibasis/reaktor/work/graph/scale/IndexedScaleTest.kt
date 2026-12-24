@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.scale

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlanSnapshot
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLedger
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Observed
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Transition
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.analysis.PathOrder
import dev.shibasis.reaktor.work.graph.analysis.criticalPath
import dev.shibasis.reaktor.work.graph.graphEta
import dev.shibasis.reaktor.work.graph.predicate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

class IndexedScaleTest {
    private val plan = WorkPlan(
        "hangar:scale", "Release",
        items = List(32) { i ->
            PlanItem("step$i", "Step $i", after = if (i == 0) emptyList() else listOf("step${i - 1}"))
        },
        createdBy = BoardActor(BoardActorKind.Person, "Owner"),
        createdAt = 1,
        updatedAt = 1,
    )

    /** Grow a single replayed chain in bounded batches. The plan is read through its actual ledger facets. */
    @Test
    fun indexedPlanReadsStayUnderFiveMillisecondsAtBothSizes() {
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(plan), 1)
        var snapshot = graph.store.snapshot()
        var count = snapshot.all<Commits>().count()
        assertEquals(plan.items.size, count)
        var previous: WorkId? = null
        for (target in listOf(55_000, 100_000)) {
            while (count < target) {
                val size = minOf(512, target - count)
                snapshot = append(snapshot, previous, size)
                previous = WorkId(snapshot.highestSlot())
                count += size
            }
            measure(snapshot, target)
        }
    }

    private fun append(at: Snapshot, previous: WorkId?, count: Int): Snapshot {
        var predecessor = previous
        var slot = at.highestSlot()
        val writes = ArrayList<Write>(2 * count)
        val observations = ArrayList<Observed>(count)
        repeat(count) {
            val condition = WorkId(++slot)
            val commitment = WorkId(++slot)
            val query = predecessor?.let { QueryExpr.CommitmentState(it, setOf(State.DISCHARGED)) }
                ?: QueryExpr.Const(Truth.UNKNOWN)
            val terms = Terms(Store.ENGINE, Store.ENGINE, condition, estimatedMillis = 1)
            writes.add(Write(condition, Proposition("Step $slot", ROOT, query = query)))
            writes.add(Write(commitment, Commits(terms, Store.ENGINE_GRANT, Store.ENGINE, ROOT, State.ACTIVE)))
            observations.add(Observed(commitment, listOfNotNull(condition.predicate, predecessor?.predicate)))
            predecessor = commitment
        }
        val transition = Transition(at.sequence + 1, "import", Store.ENGINE, null, emptyList(), 1)
        return at.apply(JournalEntry(transition, writes, observations))
    }

    private fun measure(at: Snapshot, count: Int) {
        fun read() = checkNotNull(WorkspacePlanSnapshot(at).plan(plan.thread))
        repeat(40) { assertEquals(plan.items, read().items) }
        val samples = LongArray(200) {
            val (result, elapsed) = measureTimedValue { read() }
            assertEquals(plan.items, result.items)
            elapsed.inWholeNanoseconds
        }
        samples.sort()
        val p95 = samples[189]
        val (eta, elapsed) = measureTimedValue { at.graphEta(1) }
        println("commitments=$count planItems=${plan.items.size} planReadP95Ns=$p95 graphEta=$elapsed")
        assertEquals(count, eta.open)
        assertEquals(count - plan.items.size, eta.criticalPath.size)
        assertEquals(eta.criticalPath.size.toLong(), eta.critical)
        assertTrue(p95 < 5_000_000L, "Plan read p95 at $count commitments was $p95 ns")
    }

    /** Count work independently of JVM warmup, heap pressure and machine speed. Visit the deepest node first. */
    @Test
    fun reverseOrderedChainsExpandEachNodeAndScoreEachEdgeOnce() {
        for (size in listOf(55_000, 100_000)) {
            var nodes = 0
            var edges = 0
            val path = criticalPath(
                (size downTo 1).toSet(), PathOrder.StepsThenName, { 1L },
                included = { _, _ ->
                    edges++
                    true
                },
            ) { id ->
                nodes++
                if (id == 1) emptyList() else listOf(id - 1)
            }
            assertEquals(size, nodes)
            assertEquals(size - 1, edges)
            assertEquals(size.toLong(), path.duration)
            assertEquals((1..size).toList(), path.items)
        }
    }
}
