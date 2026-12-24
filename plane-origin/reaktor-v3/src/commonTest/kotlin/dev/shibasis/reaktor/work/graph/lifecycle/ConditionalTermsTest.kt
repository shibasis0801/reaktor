package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.WeightedObligation
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.contract
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.with
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConditionalTermsTest {
    private val journal = MemoryJournal()
    private val project = Project(journal = journal)
    private val units = project.engine.add(Resource("units", 10, project.scope), 0).admitted()
    private val owner = project.actor("owner", budget = mapOf(units to 10L))
    private val worker = project.actor("worker")
    private val goal = project.flag("goal", true)
    private val minor = project.flag("minor")
    private val check = project.proposition("check", query = QueryExpr.Const(Truth.UNKNOWN))
    private val terms = Terms(worker.actor, owner.actor, goal.second)
    private val weighted = terms.copy(
        obligations = listOf(WeightedObligation(minor.second, 3), WeightedObligation(check, 2)),
        acceptanceThreshold = 3,
    )

    @Test
    fun weightsPreserveUnknownAndCannotReplaceThePrimaryPredicate() {
        val store = project.graph.store
        assertEquals(Truth.FAILS, store.view(0).accepted(weighted))
        assertEquals(Truth.UNKNOWN, store.view(0).accepted(weighted.copy(acceptanceThreshold = 2)))
        owner.propose(weighted.copy(acceptanceThreshold = 6), 0).refusal()
        owner.propose(weighted.copy(obligations = weighted.obligations.take(1) + weighted.obligations), 0).refusal()
        owner.propose(weighted.copy(obligations = listOf(WeightedObligation(check, 0))), 0).refusal()
        val work = owner.agree(weighted, worker)
        worker.set(goal.first, false, 2).admitted()
        worker.set(minor.first, true, 3).admitted()
        assertEquals(State.ACTIVE, project.state(work))
        worker.set(goal.first, true, 4).admitted()
        assertEquals(State.DISCHARGED, project.state(work))
    }

    @Test
    fun conditionalDecisionKeepsLeaseAndEscrowUntilTimelyFollowUp() {
        val follow = terms.copy(
            creditorDecides = true, lease = setOf(minor.first), followUp = minor.second, curePeriod = 5,
        )
        val (deal, result) = owner.contract(worker.actor, follow, 10, units, 100, 1)
        result.admitted()
        worker.decide(deal.payment, Stance.ADOPT, 1).admitted()
        owner.commit(deal.payment, 1).admitted()
        worker.commit(deal.work, 1).admitted()
        owner.decide(deal.work, Stance.ADOPT, 2).admitted()
        assertEquals(2L, project.commitment(deal.work).acceptedAt)
        assertEquals(deal.work, project.snapshot.leaseHolder(minor.first))
        assertEquals(State.CONDITIONAL, project.state(deal.payment))
        owner.decide(deal.work, Stance.ADOPT, 3).refusal()
        worker.transfer(deal.escrow, worker.actor, 4).refusal()
        assertNull((project.snapshot[deal.escrow] as Uses).disposition)
        worker.set(minor.first, true, 7).admitted()
        assertEquals(State.DISCHARGED, project.state(deal.work))
        assertNull(project.snapshot.leaseHolder(minor.first))
        worker.decide(deal.payment, Stance.ADOPT, 8).admitted()
        assertTrue(journal.entries().last().writes.map { it.id }.containsAll(listOf(deal.payment, deal.escrow)))
        assertEquals(project.snapshot.digest(), Store.replay(journal.entries()).digest())
    }

    @Test
    fun automaticAndDeemedAcceptanceCannotSkipOutstandingConditions() {
        val held = owner.agree(terms.copy(followUp = minor.second, curePeriod = 3), worker)
        val review = owner.agree(weighted.copy(creditorDecides = true, review = 1, deemedAccepted = true), worker)
        worker.report(review, "submitted", 2).admitted()
        project.graph.tick(5)
        assertEquals(State.VIOLATED, project.state(held))
        assertEquals(State.ACTIVE, project.state(review))
        assertTrue(project.commitment(review).inReview)
    }

    @Test
    fun deadlinesAndCadenceSurviveReplayAndLateObservationsCannotCure() {
        val invariant = terms.copy(temporal = Temporal.MAINTAIN, cadence = 5, curePeriod = 3)
        val work = owner.agree(invariant, worker)
        project.graph.tick(13)
        assertEquals(16L, project.graph.nextDue(13))
        fun observe(value: Boolean, now: Long) {
            val subject = project.snapshot[goal.first] as Subject
            project.engine.observe(goal.first, subject.with(value), now).admitted()
        }
        observe(false, 14)
        observe(true, 17)
        assertFalse(project.commitment(work).atRisk)
        project.graph.tick(18)
        observe(false, 19)
        val restarted = WorkGraph(Store(initial = Store.replay(journal.entries())))
        assertEquals(21L, restarted.nextDue(19))
        project.graph.tick(21)
        restarted.tick(21)
        assertEquals(23L, restarted.nextDue(21))
        assertEquals(project.snapshot.digest(), restarted.store.snapshot().digest())
        observe(true, 23)
        assertEquals(State.VIOLATED, project.state(work))
        assertEquals(project.snapshot.digest(), Store.replay(journal.entries()).digest())
    }
}
