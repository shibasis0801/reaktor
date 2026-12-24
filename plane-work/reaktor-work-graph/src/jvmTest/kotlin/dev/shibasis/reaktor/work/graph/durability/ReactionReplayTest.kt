@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.durability

import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Observed
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Transition
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.hash.Divergence
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.requireAdmitted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReactionReplayTest {
    private fun condition(index: Int) = WorkId(3 + 2 * index)
    private fun obligation(index: Int) = WorkId(4 + 2 * index)

    private fun segment(revision: Long, indices: List<Int>): JournalEntry {
        val writes = mutableListOf<Write>()
        val observed = mutableListOf<Observed>()
        for (i in indices) {
            val predecessor = if (i == 0) null else obligation(i - 1)
            val query = predecessor?.let { QueryExpr.CommitmentState(it, setOf(State.DISCHARGED)) }
                ?: QueryExpr.Const(Truth.UNKNOWN)
            val terms = Terms(Store.ENGINE, Store.ENGINE, condition(i))
            writes += Write(condition(i), Proposition("Step $i", ROOT, query = query))
            writes += Write(obligation(i), Commits(terms, Store.ENGINE_GRANT, Store.ENGINE, ROOT, State.ACTIVE))
            observed += Observed(obligation(i), listOfNotNull(condition(i).predicate, predecessor?.predicate))
        }
        return JournalEntry(Transition(revision, "import", Store.ENGINE, null, emptyList(), 1), writes, observed)
    }

    @Test
    fun tenThousandDischargesReplayFromTheExactHalfwayPrefixAndRejectAGap() {
        val journal = StagedJournal()
        val store = Store(journal = journal)
        val history = (0 until 10_000).chunked(250).mapIndexed { i, batch -> segment(i + 1L, batch) }
        store.loadHistory(history)
        val graph = WorkGraph(store)
        graph.engine.write(condition(0), 2) { (it as Proposition).copy(query = QueryExpr.Const(Truth.HOLDS)) }
            .requireAdmitted()
        assertEquals(0L, store.observerFailureCount)
        val entries = journal.entries
        assertEquals(10_000, entries.count { it.transition.verb == "discharge" })
        val middle = history.size + 1 + 5_000
        val prefix = Store.replay(entries.take(middle))
        assertEquals(State.DISCHARGED, (prefix[obligation(4_999)] as Commits).state)
        assertEquals(State.ACTIVE, (prefix[obligation(5_000)] as Commits).state)
        assertFailsWith<Divergence> { Store.replay(entries.drop(middle + 1), prefix) }
        val restored = Store.replay(entries.drop(middle), prefix)
        assertEquals(State.DISCHARGED, (restored[obligation(9_999)] as Commits).state)
        assertEquals(store.snapshot().digest(), restored.digest())
    }
}
