package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import dev.shibasis.reaktor.work.graph.commercial.CommercialAcceptanceCriterion
import dev.shibasis.reaktor.work.graph.commercial.CommercialTerms
import dev.shibasis.reaktor.work.graph.commercial.DefectReference
import dev.shibasis.reaktor.work.graph.commercial.QualifyingDelivery
import dev.shibasis.reaktor.work.graph.commercial.SettlementReceiptRecord
import dev.shibasis.reaktor.work.graph.commercial.commercialContract
import dev.shibasis.reaktor.work.graph.commercial.recordSettlementEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CommercialSettlementVerificationTest {
    @Test
    fun threeTrackStateMachinesAreValidAndGenerateTlaFragments() {
        val workCheck = WorkTrackMachine.assertValid()
        val fundCheck = FundingTrackMachine.assertValid()
        val transferCheck = ProviderTransferMachine.assertValid()
        assertTrue(workCheck.unreachable.isEmpty() && workCheck.sinks.isEmpty())
        assertTrue(fundCheck.unreachable.isEmpty() && fundCheck.sinks.isEmpty())
        assertTrue(transferCheck.unreachable.isEmpty() && transferCheck.sinks.isEmpty())
        assertTrue(WorkTrackMachine.tla("WorkTrack").contains("MODULE WorkTrack"))
        assertTrue(FundingTrackMachine.tla("FundingTrack").contains("MODULE FundingTrack"))
        assertTrue(ProviderTransferMachine.tla("ProviderTransfer").contains("MODULE ProviderTransfer"))
    }

    @Test
    fun ec01AndEc02SingleConservingDispositionAndBoundedTransfers() {
        val ledger = SimulatedSettlementLedger(SettlementExecutionMode.SimulatedOnly)
        assertIs<SettlementResult.Applied>(ledger.registerMilestone("m1", "digest-1", "USD", 1_000L))

        // Attempt transfer before funding fails (EC-02)
        val unfundedAttempt = ledger.submitTransfer("m1", 500L, "digest-1", "evt-unfunded", 10L)
        assertIs<SettlementResult.Rejected>(unfundedAttempt)

        assertIs<SettlementResult.Applied>(ledger.authorizeAndReserveFunding("m1", 1_000L, "digest-1", "evt-fund-1", 11L))
        // Duplicate funding event is idempotent
        val dupFund = assertIs<SettlementResult.Applied>(
            ledger.authorizeAndReserveFunding("m1", 1_000L, "digest-1", "evt-fund-1", 12L),
        )
        assertTrue(dupFund.duplicate)
        assertEquals(1_000L, dupFund.conservation.fundedMinor)

        advanceToAccepted(ledger, "m1")

        // Over-funding transfer rejected (EC-02)
        assertIs<SettlementResult.Rejected>(ledger.submitTransfer("m1", 1_001L, "digest-1", "evt-over", 20L))

        // Submit and confirm partial payout + authorized fee + refund -> conserves F = H + P + R + C
        assertIs<SettlementResult.Applied>(ledger.submitTransfer("m1", 800L, "digest-1", "evt-sub-1", 21L))
        val confirmed = assertIs<SettlementResult.Applied>(
            ledger.confirmTransfer("m1", amountMinor = 800L, authorizedCostMinor = 50L, termsDigest = "digest-1", providerEventId = "evt-conf-1", atMs = 22L),
        )
        assertEquals(1_000L, confirmed.conservation.fundedMinor)
        assertEquals(0L, confirmed.conservation.heldMinor)
        assertEquals(800L, confirmed.conservation.netPaidMinor)
        assertEquals(150L, confirmed.conservation.refundedMinor)
        assertEquals(50L, confirmed.conservation.authorizedCostMinor)
        assertTrue(confirmed.conservation.conserved)

        // Competing second disposition rejected (EC-01)
        assertIs<SettlementResult.Rejected>(
            ledger.confirmTransfer("m1", amountMinor = 100L, termsDigest = "digest-1", providerEventId = "evt-conf-2", atMs = 23L),
        )
    }

    @Test
    fun ec03CurrencyExchangeIsExplicitAndConserving() {
        val ledger = SimulatedSettlementLedger()
        ledger.registerMilestone("m-usd", "d-usd", "USD", 1_000L)
        ledger.registerMilestone("m-eur", "d-eur", "EUR", 500L)
        ledger.authorizeAndReserveFunding("m-usd", 1_000L, "d-usd", "f-usd", 1L)
        ledger.authorizeAndReserveFunding("m-eur", 500L, "d-eur", "f-eur", 2L)

        // Currencies remain strictly partitioned
        val totals = ledger.totalsByCurrency()
        assertEquals(setOf("USD", "EUR"), totals.keys)
        assertEquals(1_000L, totals.getValue("USD").fundedMinor)
        assertEquals(500L, totals.getValue("EUR").fundedMinor)

        // Non-conserving exchange rejected
        assertFailsWith<IllegalArgumentException> {
            CurrencyExchangeTransaction("fx-bad", "USD", "EUR", 1_000L, 999L, 10L, 0L, 90L, 100L, 3L)
        }

        // Exact conserving exchange: (1000 - 10 fee - 1 residual) * 90 / 100 = 989 * 90 / 100 = 890
        val tx = CurrencyExchangeTransaction("fx-1", "USD", "EUR", 1_000L, 890L, 10L, 1L, 90L, 100L, 4L)
        assertIs<SettlementResult.Applied>(ledger.recordExchange(tx))
        assertEquals(1, ledger.exchanges().size)
    }

    @Test
    fun ec04Ec05Ec06Ec07Ec08Ec13CommercialLawSetAndClockPolicy() {
        val store = Store(laws = LawSet.Commercial.laws)
        val graph = WorkGraph(store)
        val engine = graph.engine
        val (scope, _) = engine.add(Scope("studio", ROOT), 0L)
        val (money, _) = engine.add(Resource("escrow", 500L, scope), 0L)
        val (clientId, _) = engine.add(Actor("client", ActorRole.PERSON, scope), 0L)
        val (workerId, _) = engine.add(Actor("worker", ActorRole.PERSON, scope), 0L)
        val (arbiterId, _) = engine.add(Actor("arbiter", ActorRole.PERSON, scope), 0L)
        val (fallbackId, _) = engine.add(Actor("fallback", ActorRole.PERSON, scope), 0L)
        val ordinary = Right.entries.toSet() - Right.ACT_FOR
        val (cGrant, _) = engine.grant(clientId, ordinary, scope, 0L, budget = mapOf(money to 500L))
        val (wGrant, _) = engine.grant(workerId, ordinary, scope, 0L)
        val (aGrant, _) = engine.grant(arbiterId, ordinary, scope, 0L)
        val client = graph.party(clientId, cGrant)
        val worker = graph.party(workerId, wGrant)
        val arbiter = graph.party(arbiterId, aGrant)
        val (flag, _) = engine.add(Subject(Kind.STATE, "ok", Files, "Subject", null, scope), 0L)
        val (prop, _) = engine.add(
            Proposition("done", scope, query = QueryExpr.Rule("equals", listOf(flag), mapOf("value" to "true"))),
            0L,
        )

        val terms = CommercialTerms(
            id = "c-law-1",
            revision = 1L,
            worker = workerId,
            client = clientId,
            acceptance = listOf(CommercialAcceptanceCriterion("crit-1", "Repro matched")),
            deliverBy = 50L,
            reviewDurationMs = 20L,
            paymentDurationMs = 15L,
            maximumRevisions = 2,
            disputeDurationMs = 30L,
            arbiter = arbiterId,
            fallbackArbiter = fallbackId,
            amountMinor = 250L,
            currency = "USD",
            assistancePolicy = "disclosed",
            disclosureTerms = "bench",
            fundingAuthorized = true,
        )
        val (deal, formed) = client.commercialContract(terms, prop, money, now = 1L)
        assertIs<Outcome.Admitted>(formed)
        assertIs<Outcome.Admitted>(worker.decide(deal.payment, Stance.ADOPT, 2L).second)
        assertIs<Outcome.Admitted>(client.commit(deal.payment, 2L))
        assertIs<Outcome.Admitted>(worker.commit(deal.work, 3L))
        assertIs<Outcome.Admitted>(engine.observe(flag, (store.snapshot()[flag] as Subject).copy(extent = kotlinx.serialization.json.JsonPrimitive(true)), 10L))

        worker.deliver(
            deal.work,
            QualifyingDelivery(1L, mapOf("out.csv" to "sha256:abc"), mapOf("crit-1" to "ev-1")),
            12L,
        ).second.also { assertIs<Outcome.Admitted>(it) }

        // EC-05: worker cannot self-discharge client-controlled work
        assertIs<Outcome.Refused>(worker.decide(deal.work, Stance.ADOPT, 13L).second)

        // EC-08: revoking client grant after funding preserves escrowed liabilities for arbiter resolution
        assertIs<Outcome.Admitted>(engine.revoke(cGrant, 14L))
        assertEquals(250L, store.snapshot().liveHolds(money, 14L).single().amount)
        assertIs<Outcome.Admitted>(arbiter.decide(deal.work, Stance.ADOPT, 15L).second)
        assertEquals(State.DISCHARGED, (store.snapshot()[deal.work] as Commits).state)
        assertEquals(State.ACTIVE, (store.snapshot()[deal.payment] as Commits).state)

        // Verify ReviewClockPolicy matches exact formulas t_review-end = t_d + Δr and t_payment-due = t_a + Δp
        val policy = ReviewClockPolicy(50L, 20L, 15L, 2, 30L, "arbiter", "fallback")
        assertEquals(32L, policy.reviewEndAt(12L))
        assertEquals(30L, policy.paymentDueAt(15L))
        assertEquals(ClockDisposition.PaymentProtectedDuringReview, policy.evaluatePaymentClock(25L, 12L, null, null))
        assertEquals(ClockDisposition.ReviewWindowLapsedEscalateArbiter, policy.evaluatePaymentClock(35L, 12L, null, null))
        assertEquals(ClockDisposition.DisputeWindowLapsedEscalateFallback, policy.evaluatePaymentClock(70L, 12L, null, 35L))
        assertEquals("fallback", policy.activeAuthority(70L, 12L, 35L))
        assertEquals(ClockDisposition.PaymentDue, policy.evaluatePaymentClock(28L, 12L, 15L, null))
        assertEquals(ClockDisposition.PaymentOverdue, policy.evaluatePaymentClock(31L, 12L, 15L, null))

        // Verified settlement enables final payment discharge
        assertIs<Outcome.Admitted>(
            engine.recordSettlementEvent(
                deal.settlementSubject,
                SettlementReceiptRecord("c-law-1", deal.termsDigest, "USD", 250L, true, "ev-pay-1", SettlementReceiptRecord.CONFIRMED, 20L),
                20L,
            ),
        )
        assertIs<Outcome.Admitted>(worker.decide(deal.payment, Stance.ADOPT, 21L).second)
        assertEquals(State.DISCHARGED, (store.snapshot()[deal.payment] as Commits).state)
    }

    @Test
    fun ec11Ec12AndRealMoneyDisabledGate() {
        // Real money mode fails closed in v1
        val liveDisabled = SimulatedSettlementLedger(SettlementExecutionMode.LiveDisabled)
        val liveAttempt = liveDisabled.registerMilestone("m-live", "d1", "USD", 100L)
        assertIs<SettlementResult.Rejected>(liveAttempt)
        assertEquals("REAL_MONEY_DISABLED", liveAttempt.code)

        // EC-12: cross-organization sequence monotonicity rejects duplicated/reordered transitions
        val ledger = SimulatedSettlementLedger()
        ledger.registerMilestone("m2", "d2", "USD", 500L)
        ledger.authorizeAndReserveFunding("m2", 500L, "d2", "f-1", 1L)
        assertIs<SettlementResult.Applied>(ledger.advanceWork("m2", WorkTrackState.Agreed, authoritySequence = 1L))
        assertIs<SettlementResult.Rejected>(ledger.advanceWork("m2", WorkTrackState.Active, authoritySequence = 1L))
        assertIs<SettlementResult.Applied>(ledger.advanceWork("m2", WorkTrackState.Active, authoritySequence = 2L))

        // EC-11: superseded issuance cannot reappear via replay
        assertIs<SettlementResult.Applied>(ledger.recordIssuance("m2", "iss-1"))
        assertIs<SettlementResult.Applied>(ledger.recordIssuance("m2", "iss-2", supersedesId = "iss-1"))
        val replayOld = ledger.recordIssuance("m2", "iss-1")
        assertIs<SettlementResult.Rejected>(replayOld)
        assertEquals("REPLAYED_SUPERSEDED", replayOld.code)
    }

    private fun advanceToAccepted(ledger: SimulatedSettlementLedger, milestoneId: String) {
        ledger.advanceWork(milestoneId, WorkTrackState.Agreed, 1L)
        ledger.advanceWork(milestoneId, WorkTrackState.Active, 2L)
        ledger.advanceWork(milestoneId, WorkTrackState.Delivered, 3L)
        ledger.advanceWork(milestoneId, WorkTrackState.InReview, 4L)
        ledger.advanceWork(milestoneId, WorkTrackState.Accepted, 5L)
    }
}
