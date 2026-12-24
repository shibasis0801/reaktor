package dev.shibasis.reaktor.work.graph.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.WorkId
import kotlin.test.Test

class CommitLeaseBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-v3", "CommitLease")
        val debtor = WorkId(1)
        val creditor = WorkId(2)
        val terms = Terms(debtor, creditor, WorkId(3), lease = setOf(WorkId(4)))
        val proposed = Commits(terms, creditor, debtor, WorkId(5))
        val active = proposed.activate(1L)
        val released = active.close(State.RELEASED, 2L)
        trace.observe("Init", proposed.state.ordinal)
        trace.observe("Activate", active.state.ordinal)
        trace.observe("Release", released.state.ordinal)
        trace.compare(listOf(proposed, active, active.copy(parent = WorkId(6)), released).map {
            if (it.holdsLease) 1 else 0
        })
    }
}
