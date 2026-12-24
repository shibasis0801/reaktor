@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Change
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.RetirementFixture.cycle
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.dependents
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.retirable
import dev.shibasis.reaktor.work.graph.transact
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetirementTest {
    @Test
    fun incomingReferencesAndTheCutoffProtectClosedHistory() {
        val graph = WorkGraph()
        val scope = graph.engine.add(Scope("work", ROOT), 0).admitted()
        val closed = cycle(graph, scope, 1)
        val reference = graph.engine.add(Proposition("checks prior work", scope,
            query = QueryExpr.CommitmentState(closed.id, setOf(State.RELEASED))), 5).admitted()
        val at = graph.store.snapshot()

        val unreachable = at.retirable(setOf(reference), 5, closed.region + reference)
        assertTrue(closed.id !in unreachable)
        assertTrue(closed.actor !in unreachable)
        assertIs<Outcome.Refused>(graph.engine.retire(closed.region, 5))
        assertEquals(at.digest(), graph.store.snapshot().digest())

        assertIs<Outcome.Admitted>(graph.engine.retire(closed.region + reference, 5))
        assertNotNull(graph.store.snapshot()[scope])
        assertTrue((closed.region + reference).all { graph.store.snapshot()[it] == null })

        val result = graph.engine.add(Proposition("completed", scope, query = QueryExpr.Const(Truth.UNKNOWN)), 6).admitted()
        val finished = graph.engine.propose(Terms(Store.ENGINE, Store.ENGINE, result), 6).admitted()
        graph.engine.commit(finished, 7).admitted()
        graph.engine.release(finished, 8).admitted()
        val after = graph.store.snapshot()
        assertEquals(emptySet(), after.retirable(emptySet(), 7, setOf(finished)))
        assertEquals(setOf(finished), after.retirable(emptySet(), 8, setOf(finished)))
    }

    @Test
    fun aLiveReviewGrantKeepsItsCommitmentUntilRevoked() {
        val graph = WorkGraph()
        val engine = graph.engine
        val scope = engine.add(Scope("work", ROOT), 0).admitted()
        val reviewer = engine.add(Actor("reviewer", ActorRole.PERSON, scope), 0).admitted()
        val result = engine.add(Proposition("ready for review", scope, query = QueryExpr.Const(Truth.UNKNOWN)), 0).admitted()
        val review = engine.propose(Terms(Store.ENGINE, Store.ENGINE, result, creditorDecides = true), 1).admitted()
        engine.commit(review, 2).admitted()
        engine.report(review, "delivered", 3).admitted()
        val grant = engine.authorizeReview(reviewer, review, 4).admitted()
        engine.release(review, 5).admitted()

        val region = setOf(review, grant)
        val at = graph.store.snapshot()
        assertEquals(setOf(grant), at.referencesTo(review))
        assertTrue(at.retirable(emptySet(), 5, region).isEmpty())
        assertIs<Outcome.Refused>(engine.retire(setOf(review), 5))
        engine.revoke(grant, 6).admitted()
        assertEquals(region, graph.store.snapshot().retirable(emptySet(), 6, region))
        engine.retire(region, 6).admitted()
    }

    @Test
    fun retirementDropsIndicesAndReplaysWithoutReusingAnId() {
        val journal = MemoryJournal()
        val graph = WorkGraph(Store(journal = journal))
        val scope = graph.engine.add(Scope("work", ROOT), 0).admitted()
        val closed = cycle(graph, scope, 1)
        val before = graph.store.snapshot()
        val formerHigh = before.highestSlot()
        val actor = closed.actor
        val grant = graph.engine.grant(actor, setOf(Right.WRITE), scope, 5).admitted()
        assertEquals(Clause.AUTHORITY, assertIs<Outcome.Refused>(graph.party(actor, grant).retire(closed.region, 5)).witness.clause)
        assertIs<Outcome.Refused>(graph.engine.retire(closed.region, 5))
        graph.engine.revoke(grant, 6).admitted()
        val retired = closed.region + grant
        val watched = ArrayList<WorkId>()
        graph.store.watch(retired) { _, ids -> watched += ids }
        val outcome = graph.engine.transact("retire", 6) { retire(retired) }.second
        assertIs<Outcome.Admitted>(outcome)
        assertEquals(retired, watched.toSet())

        val live = graph.store.snapshot()
        assertEquals(live.digest(), Store.replay(journal.entries()).digest())
        assertEquals(live.digest(), Snapshot.of(live.image()).digest())
        assertTrue(Store(initial = live).allocate().slot > formerHigh)
        for (id in retired) {
            assertNull(live[id])
            assertNull(live.createdAt(id))
            assertEquals(0L, live.lastWrite(id.predicate))
            assertEquals(0L, live.lastWrite(id.dependents))
            assertNull(live.admitted(id))
            assertNull(live.leaseHolder(id))
            assertTrue(live.guardsOf(id.predicate).isEmpty())
            assertTrue(live.observedBy(id).isEmpty())
            assertTrue(live.delegationsOf(id).isEmpty())
            assertTrue(live.holdsOn(id).isEmpty())
            assertTrue(live.incident(id).isEmpty())
            assertTrue(live.referencesTo(id).isEmpty())
        }
        assertTrue(live.incident(scope).none { it in retired })
        assertTrue(live.referencesTo(scope).none { it in retired })

        val stale = graph.store.submit(Submission(Store.ENGINE, Store.ENGINE_GRANT, 7, Change {
            Patch("stale", mapOf(graph.store.allocate() to Proposition("old source", scope, query = QueryExpr.Holds(actor))))
        }, base = before))
        assertEquals(Clause.FRESHNESS, assertIs<Outcome.Refused>(stale).witness.clause)
    }
}
