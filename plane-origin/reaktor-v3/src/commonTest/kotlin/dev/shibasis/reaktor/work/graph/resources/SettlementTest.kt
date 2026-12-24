package dev.shibasis.reaktor.work.graph.resources

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Contract
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.consumed
import dev.shibasis.reaktor.work.graph.contract
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.liveHolds
import dev.shibasis.reaktor.work.graph.received
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.retirable
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.spent
import dev.shibasis.reaktor.work.graph.transact
import dev.shibasis.reaktor.work.graph.trialTransact
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettlementTest {
    private val journal = MemoryJournal()
    private val project = Project(journal = journal)
    private val units = project.engine.add(Resource("units", 100, project.scope), 0).admitted()
    private val payer = project.actor("payer", budget = mapOf(units to 100))
    private val payee = project.actor("payee")
    private val arbiter = project.actor("arbiter")
    private val other = project.actor("other")
    private val done = project.flag("done")
    private val terms = Terms(payee.actor, payer.actor, done.second, deadline = 10, arbiter = arbiter.actor)

    private fun fund(): Contract {
        val (deal, outcome) = payer.contract(payee.actor, terms, 60, units, 12, 1)
        outcome.admitted()
        payee.decide(deal.payment, Stance.ADOPT, 1).admitted()
        payer.commit(deal.payment, 1).admitted()
        payee.commit(deal.work, 1).admitted()
        return deal
    }

    @Test
    fun escrowSurvivesDefaultExpiryGrantRevocationAndRestartUntilAuthorizedDisposition() {
        val deal = fund()
        project.graph.tick(20)
        assertEquals(State.VIOLATED, project.state(deal.payment))
        assertEquals(40L, project.snapshot.available(units, 20, 50, 20))
        assertEquals(60L, project.snapshot.spent(payer.grant, units))
        assertFalse(deal.escrow in project.snapshot.retirable(emptySet(), 20))
        payer.releaseHold(deal.escrow, 20).refusal()
        other.releaseHold(deal.escrow, 20).refusal()
        payee.transfer(deal.escrow, payee.actor, 20).refusal()
        arbiter.transfer(deal.escrow, other.actor, 20).refusal()
        project.engine.revoke(payer.grant, 21).admitted()
        val restored = Store.replay(journal.entries())
        assertEquals(60L, restored.liveHolds(units, 100).single().amount)
        val split = Allocation(released = 10, transferred = 50, recipient = payee.actor)
        arbiter.settle(deal.escrow, split, 22).admitted()
        val snapshot = project.snapshot
        assertEquals(State.VIOLATED, project.state(deal.payment))
        assertEquals(Disposition(split, arbiter.actor, arbiter.grant, 22), (snapshot[deal.escrow] as Uses).disposition)
        assertEquals(50L, snapshot.spent(payer.grant, units))
        assertEquals(50L, snapshot.received(payee.actor, units))
        assertEquals(50L, snapshot.available(units, 22, 50, 22))
        assertTrue(snapshot.liveHolds(units, 22).isEmpty())
        assertFalse(deal.escrow in snapshot.retirable(emptySet(), 100))
        assertEquals(snapshot.digest(), Store.replay(journal.entries()).digest())
        arbiter.settle(deal.escrow, split, 23).refusal()
        payee.releaseHold(deal.escrow, 23).refusal()
        assertTrue(snapshot === project.snapshot)
    }

    @Test
    fun cancellingPaymentCannotReclaimEscrowAndTheBeneficiaryMayRefundIt() {
        val deal = fund()
        payer.cancel(deal.payment, "withdraw", 2).admitted()
        assertEquals(40L, project.snapshot.available(units, 100, 200, 100))
        assertEquals(60L, project.snapshot.spent(payer.grant, units))
        payer.write(deal.escrow, 3) { (it as Uses).copy(escrow = null) }.refusal()
        payer.transact("rewrite", 3) {
            write(deal.escrow) { (it as Uses).copy(escrow = null) }
            releaseHold(deal.escrow)
        }.second.refusal()
        payee.releaseHold(deal.escrow, 4).admitted()
        assertEquals(100L, project.snapshot.available(units, 4, 30, 4))
        assertEquals(0L, project.snapshot.spent(payer.grant, units))
        arbiter.consume(deal.escrow, 5).refusal()
    }

    @Test
    fun lateSettlementBeforeTheNextTickStillRecordsTheDefault() {
        val deal = fund()
        payee.set(done.first, true, 3).admitted()
        payee.transfer(deal.escrow, payee.actor, 13).admitted()
        assertEquals(State.VIOLATED, project.state(deal.payment))
        assertEquals(60L, project.snapshot.received(payee.actor, units))
        assertEquals(project.snapshot.digest(), Store.replay(journal.entries()).digest())
    }

    @Test
    fun adoptionAndPaymentAreAtomicAndPaymentIsNeverRecycled() {
        val deal = fund()
        payee.set(done.first, true, 3).admitted()
        assertEquals(State.ACTIVE, project.state(deal.payment))
        payee.decide(deal.payment, Stance.ADOPT, 4).admitted()
        assertEquals(State.DISCHARGED, project.state(deal.payment))
        assertEquals(60L, project.snapshot.received(payee.actor, units))
        assertEquals(40L, project.snapshot.available(units, 20, 40, 20))
        val effects = journal.entries().last().writes.map { it.id }
        assertTrue(effects.containsAll(listOf(deal.escrow, deal.payment)))
        payee.transfer(deal.escrow, payee.actor, 5).refusal()
        payee.decide(deal.payment, Stance.ADOPT, 5).refusal()
    }

    @Test
    fun onlyTheOriginalGrantCanSpendAndAConflictingFutureHoldPreventsConsumption() {
        val job = payer.agree(terms.copy(debtor = payer.actor), payer)
        val first = payer.reserve(job, units, 60, 1, 5, 1).admitted()
        val laterOwner = project.actor("other holder", budget = mapOf(units to 100))
        val later = laterOwner.agree(terms.copy(debtor = laterOwner.actor, creditor = laterOwner.actor), laterOwner)
        val future = laterOwner.reserve(later, units, 70, 5, 10, 1).admitted()
        val alternate = project.engine.grant(payer.actor, setOf(Right.RESERVE), project.scope, 1).admitted()
        project.graph.party(payer.actor, alternate).releaseHold(first, 2).refusal()
        assertEquals(Clause.AUTHORITY, payer.consume(first, 2).refusal().clause)
        laterOwner.consume(future, 2).refusal()
        laterOwner.releaseHold(future, 2).admitted()
        payer.consume(first, 2).admitted()
        assertEquals(60L, project.snapshot.consumed(units))
        assertEquals(40L, project.snapshot.available(units, 100, 200, 100))
        payer.releaseHold(first, 3).refusal()
    }

    @Test
    fun compoundSettlementRollsBackOnRefusalAndCanImmediatelyReuseOnlyReleasedUnits() {
        val job = payer.agree(terms.copy(debtor = payer.actor), payer)
        val hold = payer.reserve(job, units, 100, 1, 10, 1).admitted()
        val base = project.snapshot
        payer.trialTransact("trial", 2) { transfer(hold, payee.actor) }.second.admitted()
        payer.transact("twice", 2) {
            releaseHold(hold)
            consume(hold)
        }.second.refusal()
        assertTrue(base === project.snapshot)
        assertNull((project.snapshot[hold] as Uses).disposition)
        payer.transact("split", 2) {
            settle(hold, Allocation(consumed = 40, released = 60))
            val replacement = reserve(job, units, 60, 2, 10)
            transfer(replacement, payee.actor)
        }.second.admitted()
        assertEquals(40L, project.snapshot.consumed(units))
        assertEquals(60L, project.snapshot.received(payee.actor, units))
        assertEquals(100L, project.snapshot.spent(payer.grant, units))
        assertEquals(0L, project.snapshot.available(units, 2, 9, 2))
    }

    @Test
    fun randomizedPartitionsConserveTheWholeLedgerAndAreSingleUse() {
        val random = Random(311)
        val job = payer.agree(terms.copy(debtor = payer.actor), payer)
        var remaining = 100L
        var burned = 0L
        var paid = 0L
        repeat(64) {
            val amount = random.nextLong(1, minOf(remaining, 4) + 1)
            val hold = payer.reserve(job, units, amount, 1, 20, 1).admitted()
            val consumed = random.nextLong(0, amount + 1)
            val transfer = random.nextLong(0, amount - consumed + 1)
            val refund = amount - consumed - transfer
            val split = Allocation(consumed, refund, transfer, payee.actor.takeIf { transfer > 0 })
            payer.settle(hold, split, 1).admitted()
            payer.settle(hold, split, 1).refusal()
            burned += consumed
            paid += transfer
            remaining -= consumed + transfer
            val snapshot = project.snapshot
            assertEquals(burned, snapshot.consumed(units))
            assertEquals(paid, snapshot.received(payee.actor, units))
            assertEquals(remaining, snapshot.available(units, 1, 20, 1))
            assertEquals(100L, remaining + snapshot.spent(payer.grant, units))
            if (remaining == 0L) return
        }
    }

    @Test
    fun invalidSplitsAndArithmeticWraparoundCannotCreateUnits() {
        val resource = project.engine.add(Resource("large", Long.MAX_VALUE, project.scope), 0).admitted()
        val holder = project.actor("holder", budget = mapOf(resource to Long.MAX_VALUE))
        val job = holder.agree(terms.copy(debtor = holder.actor, creditor = holder.actor), holder)
        val hold = holder.reserve(job, resource, Long.MAX_VALUE, 1, 10, 1).admitted()
        for (bad in listOf(
            Allocation(consumed = -1), Allocation(consumed = Long.MAX_VALUE, released = 1),
            Allocation(transferred = Long.MAX_VALUE), Allocation(released = Long.MAX_VALUE, recipient = other.actor),
            Allocation(consumed = Long.MAX_VALUE, released = Long.MAX_VALUE, transferred = 1, recipient = payee.actor),
        )) holder.settle(hold, bad, 2).refusal()
        holder.transfer(hold, payee.actor, 2).admitted()
        assertEquals(0L, project.snapshot.available(resource, 1, 10, 2))
        assertEquals(Long.MAX_VALUE, project.snapshot.received(payee.actor, resource))
    }
}
