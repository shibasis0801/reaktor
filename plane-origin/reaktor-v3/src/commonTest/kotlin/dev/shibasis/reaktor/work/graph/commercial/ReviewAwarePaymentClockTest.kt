package dev.shibasis.reaktor.work.graph.commercial

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.evaluate
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewAwarePaymentClockTest {
    private val project = Project()
    private val units = project.engine.add(Resource("escrow-usd", 1_000, project.scope), 0).admitted()
    private val client = project.actor("client", budget = mapOf(units to 1_000))
    private val worker = project.actor("worker")
    private val arbiter = project.actor("arbiter")
    private val fallbackArbiter = project.actor("fallback-arbiter")
    private val done = project.flag("deliverable verified")

    private fun sampleTerms(
        deliverBy: Long = 50L,
        reviewDurationMs: Long = 20L,
        paymentDurationMs: Long = 15L,
        maximumRevisions: Int = 2,
        disputeDurationMs: Long = 25L,
        nonCommercial: Boolean = false,
        fundingAuthorized: Boolean = true,
        amountMinor: Long = if (nonCommercial) 0L else 300L,
    ) = CommercialTerms(
        id = "eng-repro-1",
        revision = 1L,
        worker = worker.actor,
        client = client.actor,
        acceptance = listOf(
            CommercialAcceptanceCriterion("crit-seed", "5-seed variance reproduced"),
            CommercialAcceptanceCriterion("crit-manifest", "Pinned manifest digest verified"),
        ),
        deliverBy = deliverBy,
        reviewDurationMs = reviewDurationMs,
        paymentDurationMs = paymentDurationMs,
        maximumRevisions = maximumRevisions,
        disputeDurationMs = disputeDurationMs,
        arbiter = arbiter.actor,
        fallbackArbiter = fallbackArbiter.actor,
        amountMinor = amountMinor,
        currency = "USD",
        assistancePolicy = "disclosed-tools-allowed",
        disclosureTerms = "bench-scoped",
        nonCommercial = nonCommercial,
        fundingAuthorized = fundingAuthorized,
    )

    private fun activateContract(terms: CommercialTerms = sampleTerms()): CommercialContract {
        val (deal, outcome) = client.commercialContract(terms, done.second, units, now = 1L)
        outcome.admitted()
        worker.decide(deal.payment, Stance.ADOPT, 2L).admitted()
        client.commit(deal.payment, 2L).admitted()
        worker.commit(deal.work, 3L).admitted()
        return deal
    }

    @Test
    fun ordinaryProgressReportDoesNotStartReviewClock() {
        val deal = activateContract()
        worker.report(deal.work, "50% complete progress check-in", 10L).admitted()
        val work = project.commitment(deal.work)
        assertFalse(work.inReview, "Progress reports must never start the commercial review clock")
        assertEquals(0L, work.deliveryRevision)
    }

    @Test
    fun timelyQualifyingDeliverySurvivesClientReviewDelayAndArbitration() {
        val deal = activateContract(sampleTerms(deliverBy = 50L, reviewDurationMs = 20L, paymentDurationMs = 15L, disputeDurationMs = 25L))
        worker.set(done.first, true, 40L).admitted()
        val delivery = QualifyingDelivery(
            revision = 1L,
            artifactDigests = mapOf("report.json" to "sha256:aaa"),
            criterionEvidenceRefs = mapOf("crit-seed" to "ev-1", "crit-manifest" to "ev-2"),
            complete = true,
            summary = "Initial complete delivery",
        )
        worker.deliver(deal.work, delivery, 45L).second.admitted()
        assertTrue(project.commitment(deal.work).inReview)
        assertEquals(65L, project.commitment(deal.work).reviewEnds)

        // Advance well past deliverBy (50) and into review window (60) -> payment stays CONDITIONAL, not VIOLATED
        project.graph.tick(60L)
        assertEquals(State.ACTIVE, project.state(deal.work))
        assertEquals(State.CONDITIONAL, project.state(deal.payment))

        // Advance past review window (66) -> escalates to primary arbiter and opens dispute clock; payment STILL protected
        project.graph.tick(66L)
        val afterLapse = project.commitment(deal.work)
        assertEquals(setOf(arbiter.actor), afterLapse.escalation?.to)
        assertEquals(66L, afterLapse.disputeSince)
        assertEquals(State.CONDITIONAL, project.state(deal.payment))

        // Advance past primary dispute duration (66 + 25 = 91 -> tick 92) -> escalates to fallback arbiter; payment STILL protected
        project.graph.tick(92L)
        assertEquals(setOf(fallbackArbiter.actor), project.commitment(deal.work).escalation?.to)
        assertEquals(State.CONDITIONAL, project.state(deal.payment))

        // Fallback arbiter accepts work at t_a = 95 -> payment activates with t_payment-due = 95 + 15 = 110
        fallbackArbiter.decide(deal.work, Stance.ADOPT, 95L).admitted()
        assertEquals(State.DISCHARGED, project.state(deal.work))
        val activePayment = project.commitment(deal.payment)
        assertEquals(State.ACTIVE, activePayment.state)
        assertEquals(95L, activePayment.activatedAt)
        assertEquals(110L, activePayment.dueAt)
    }

    @Test
    fun paymentRequiresVerifiedSettlementReceiptInsteadOfConstTruth() {
        val terms = sampleTerms()
        val deal = activateContract(terms)
        worker.set(done.first, true, 10L).admitted()
        worker.deliver(
            deal.work,
            QualifyingDelivery(
                revision = 1L,
                artifactDigests = mapOf("artifact.bin" to "sha256:111"),
                criterionEvidenceRefs = mapOf("crit-seed" to "e1", "crit-manifest" to "e2"),
            ),
            12L,
        ).second.admitted()
        client.decide(deal.work, Stance.ADOPT, 15L).admitted()
        assertEquals(State.ACTIVE, project.state(deal.payment))

        // Without provider confirmation, payment acceptance predicate is UNKNOWN and cannot discharge
        assertEquals(Truth.UNKNOWN, project.snapshot.evaluate(project.commitment(deal.payment).terms.acceptanceExpr, 16L).truth)
        worker.decide(deal.payment, Stance.ADOPT, 16L).refusal()
        worker.transfer(deal.escrow!!, worker.actor, 16L).refusal()

        // Mismatched terms digest fails settlement predicate (EC-04)
        project.engine.recordSettlementEvent(
            deal.settlementSubject,
            SettlementReceiptRecord(
                settlementId = terms.id,
                termsDigest = "tampered-digest",
                currency = "USD",
                amountMinor = 300L,
                funded = true,
                providerEventId = "evt-bad",
                state = SettlementReceiptRecord.CONFIRMED,
                observedAt = 17L,
            ),
            17L,
        ).admitted()
        assertEquals(Truth.FAILS, project.snapshot.evaluate(project.commitment(deal.payment).terms.acceptanceExpr, 17L).truth)
        worker.decide(deal.payment, Stance.ADOPT, 18L).refusal()

        // Verified matching provider confirmation enables atomic payment discharge
        project.engine.recordSettlementEvent(
            deal.settlementSubject,
            SettlementReceiptRecord(
                settlementId = terms.id,
                termsDigest = deal.termsDigest,
                currency = "USD",
                amountMinor = 300L,
                funded = true,
                providerEventId = "evt-confirmed-1",
                state = SettlementReceiptRecord.CONFIRMED,
                observedAt = 19L,
            ),
            19L,
        ).admitted()
        worker.decide(deal.payment, Stance.ADOPT, 20L).admitted()
        assertEquals(State.DISCHARGED, project.state(deal.payment))
        assertEquals(300L, (project.snapshot[deal.escrow] as Uses).disposition?.allocation?.transferred)
    }

    @Test
    fun rejectionRequiresCriterionCitedDefectAndBoundsRevisions() {
        val deal = activateContract(sampleTerms(maximumRevisions = 1))
        val delivery1 = QualifyingDelivery(
            revision = 1L,
            artifactDigests = mapOf("report.json" to "sha256:v1"),
            criterionEvidenceRefs = mapOf("crit-seed" to "e1", "crit-manifest" to "e2"),
        )
        worker.deliver(deal.work, delivery1, 10L).second.admitted()

        // Plain decide REJECT without typed defects is refused (EC-13)
        client.decide(deal.work, Stance.REJECT, 12L).refusal()

        // Out-of-scope criterion rejected (EC-13)
        val outOfScope = DefectReference("crit-unrelated", 1L, "report.json", "Extra feature", "ev-x")
        client.rejectDelivery(deal.work, listOf(outOfScope), 12L).second.refusal()

        // Stale revision rejected (EC-13)
        val staleRev = DefectReference("crit-seed", 99L, "report.json", "Wrong revision", "ev-x")
        client.rejectDelivery(deal.work, listOf(staleRev), 12L).second.refusal()

        // Valid criterion-cited defect returns work to active with extended deadline
        val validDefect = DefectReference("crit-seed", 1L, "report.json", "Seed 4 omitted", "ev-diff-1")
        client.rejectDelivery(deal.work, listOf(validDefect), 15L).second.admitted()
        val resumed = project.commitment(deal.work)
        assertFalse(resumed.inReview)
        assertEquals(1L, resumed.lastRejectedRevision)
        assertEquals(1, resumed.revisionCount)
        assertEquals(55L, resumed.dueAt)

        // Resubmitting same revision 1 is refused; must exceed lastRejectedRevision
        worker.deliver(deal.work, delivery1, 20L).second.refusal()

        // Delivering revision 2 succeeds, and a second rejection exceeds maximumRevisions=1 -> dispute
        val delivery2 = delivery1.copy(revision = 2L, artifactDigests = mapOf("report.json" to "sha256:v2"))
        worker.deliver(deal.work, delivery2, 22L).second.admitted()
        val defect2 = validDefect.copy(deliveryRevision = 2L, defectDescription = "Still missing seed 4")
        client.rejectDelivery(deal.work, listOf(defect2), 25L).second.admitted()
        assertEquals(25L, project.commitment(deal.work).disputeSince)
        assertEquals(setOf(arbiter.actor), project.commitment(deal.work).escalation?.to)
    }

    @Test
    fun formationEnforcesArbiterIndependenceFundingAndDistinctParties() {
        val conflicted = sampleTerms().copy(
            conflictingRelationships = mapOf(arbiter.actor to setOf(worker.actor)),
        )
        assertEquals(
            Clause.VALIDITY,
            client.commercialContract(conflicted, done.second, units, now = 1L).second.refusal().clause,
        )

        val unfunded = sampleTerms(fundingAuthorized = false)
        assertEquals(
            Clause.VALIDITY,
            client.commercialContract(unfunded, done.second, units, now = 1L).second.refusal().clause,
        )

        val mismatchedDigest = sampleTerms()
        assertEquals(
            Clause.VALIDITY,
            client.commercialContract(
                mismatchedDigest,
                done.second,
                units,
                now = 1L,
                workerConsentedDigest = "different-digest",
            ).second.refusal().clause,
        )
    }
}
