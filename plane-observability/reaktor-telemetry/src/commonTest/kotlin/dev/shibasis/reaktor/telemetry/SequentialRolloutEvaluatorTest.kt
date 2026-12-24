package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.telemetry.rollout.BernoulliConfidenceSequence
import dev.shibasis.reaktor.telemetry.rollout.BlastRadius
import dev.shibasis.reaktor.telemetry.rollout.FailureRateBounds
import dev.shibasis.reaktor.telemetry.rollout.PiiScrubber
import dev.shibasis.reaktor.telemetry.rollout.RankedSuspect
import dev.shibasis.reaktor.telemetry.rollout.RolloutDecision
import dev.shibasis.reaktor.telemetry.rollout.RolloutGuardrailConfig
import dev.shibasis.reaktor.telemetry.rollout.RolloutObservation
import dev.shibasis.reaktor.telemetry.rollout.RootCausePacket
import dev.shibasis.reaktor.telemetry.rollout.SequentialRolloutEvaluator
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SequentialRolloutEvaluatorTest {

    @Test
    fun haltsOnStatisticallySignificantRegressionAndMatchesMsprtFormula() {
        val config = RolloutGuardrailConfig(alpha = 0.01, tau = 0.05, advanceDelta = 0.01)
        val evaluator = SequentialRolloutEvaluator(config)
        val observation = RolloutObservation(
            metricName = "http.error_rate",
            candidateDigest = "sha256:cand-abc123",
            baselineSamples = 1_000,
            baselineFailures = 10,
            candidateSamples = 1_000,
            candidateFailures = 60,
            blastRadius = BlastRadius(
                affectedRoutes = listOf("/v1/orders", "/v1/checkout"),
                affectedTenantsCount = 12,
                trafficSharePercent = 50.0,
                estimatedImpactedRequests = 50,
            ),
            suspects = (1..8).map { rank ->
                RankedSuspect(
                    id = "commit-$rank",
                    kind = "change",
                    score = rank * 0.1,
                    summary = "suspect $rank",
                    evidenceDigest = "sha256:ev-$rank",
                )
            },
            evidenceDigests = listOf("sha256:trace-1", "sha256:trace-2"),
        )

        val decision = assertIs<RolloutDecision.Halt>(evaluator.evaluate(observation))
        val pb = 10.0 / 1000.0
        val pc = 60.0 / 1000.0
        val expectedTheta = pc - pb
        val expectedVar = pb * (1.0 - pb) / 1000.0 + pc * (1.0 - pc) / 1000.0
        val tau2 = 0.05 * 0.05
        val expectedLambda = sqrt(expectedVar / (expectedVar + tau2)) *
            exp((tau2 * expectedTheta * expectedTheta) / (2.0 * expectedVar * (expectedVar + tau2)))

        assertTrue(abs(decision.statistics.thetaHat - expectedTheta) < 1e-12)
        assertTrue(abs(decision.statistics.variance - expectedVar) < 1e-12)
        assertTrue(abs(decision.statistics.likelihoodRatio - expectedLambda) / expectedLambda < 1e-9)
        assertTrue(decision.statistics.likelihoodRatio >= 1.0 / config.alpha)
        assertEquals(RootCausePacket.MAX_SUSPECTS, decision.packet.suspects.size)
        assertEquals("commit-8", decision.packet.suspects.first().id, "suspects must be ranked descending by score")
        assertTrue(decision.encodedPacketJson.encodeToByteArray().size <= RootCausePacket.MAX_PACKET_BYTES)
    }

    @Test
    fun advancesWhenUpperConfidenceBoundIsBelowDeltaAndNeverHaltsOnImprovement() {
        val config = RolloutGuardrailConfig(alpha = 0.01, tau = 0.05, advanceDelta = 0.01, minSamplesPerArm = 1_000)
        val evaluator = SequentialRolloutEvaluator(config)

        val improvement = RolloutObservation(
            metricName = "http.error_rate",
            candidateDigest = "sha256:better-release",
            baselineSamples = 5_000,
            baselineFailures = 200,
            candidateSamples = 5_000,
            candidateFailures = 25,
        )
        val decision = assertIs<RolloutDecision.Advance>(evaluator.evaluate(improvement))
        assertTrue(decision.statistics.thetaHat < 0.0)
        assertTrue(decision.statistics.worstCaseRegression < config.advanceDelta)

        val neutralSafe = RolloutObservation(
            metricName = "http.error_rate",
            candidateDigest = "sha256:safe-release",
            baselineSamples = 10_000,
            baselineFailures = 50,
            candidateSamples = 10_000,
            candidateFailures = 50,
        )
        val neutralDecision = assertIs<RolloutDecision.Advance>(evaluator.evaluate(neutralSafe))
        assertTrue(neutralDecision.statistics.worstCaseRegression < config.advanceDelta)
    }

    @Test
    fun aCandidateFailingOnePercentOfTheTimeAdvancesWithLessThanAlphaChanceAtFourHundredObservations() {
        val config = RolloutGuardrailConfig(alpha = 0.01, advanceDelta = 0.01)
        val evaluator = SequentialRolloutEvaluator(config)
        val samples = 400L
        val rate = 0.01

        val clean = assertIs<RolloutDecision.Continue>(evaluator.evaluate(errorRate(0, samples, 0, samples)))
        assertEquals("inconclusive", clean.reason)
        assertTrue(clean.statistics.worstCaseRegression >= config.advanceDelta)
        val onePercent = assertIs<RolloutDecision.Continue>(evaluator.evaluate(errorRate(0, samples, 4, samples)))
        assertEquals("inconclusive", onePercent.reason)

        var chance = (1.0 - rate).pow(samples.toInt())
        var advanced = 0.0
        for (failures in 0L..samples) {
            val decision = evaluator.evaluate(errorRate(0, samples, failures, samples))
            if (decision is RolloutDecision.Advance) advanced += chance
            chance *= (samples - failures).toDouble() / (failures + 1).toDouble() * rate / (1.0 - rate)
        }
        assertTrue(advanced <= config.alpha, "a true 1% regression advanced with probability $advanced")

        assertIs<RolloutDecision.Advance>(evaluator.evaluate(errorRate(0, 1_000, 0, 1_000)))
    }

    @Test
    fun eachBoundSitsWhereTheMixtureMartingaleReachesOneOverAlpha() {
        val alpha = 0.005
        for ((failures, samples) in listOf(0L to 400L, 4L to 400L, 50L to 10_000L)) {
            val bounds = BernoulliConfidenceSequence.bounds(failures, samples, alpha)
            val rate = failures.toDouble() / samples.toDouble()
            assertTrue(bounds.lower <= rate && rate < bounds.upper, "$failures/$samples: $bounds")
            val floor = lnJeffreysEvidence(failures, samples) - ln(1.0 / alpha)
            assertEquals(floor, lnLikelihood(failures, samples, bounds.upper), 1e-8)
            if (failures > 0) assertEquals(floor, lnLikelihood(failures, samples, bounds.lower), 1e-8)
        }
        assertEquals(0.0219229391315011, BernoulliConfidenceSequence.bounds(0, 400, alpha).upper, 1e-12)
        assertEquals(FailureRateBounds.Unknown, BernoulliConfidenceSequence.bounds(0, 0, alpha))
    }

    @Test
    fun armsTooLargeToAddAsLongsStillHoldABrokenSplit() {
        val evaluator = SequentialRolloutEvaluator()
        val hold = assertIs<RolloutDecision.SrmHold>(evaluator.evaluate(errorRate(0, Long.MAX_VALUE - 10, 0, 20)))
        assertTrue(hold.observedCandidateShare > 0.0 && hold.observedCandidateShare < 1.0)
        assertTrue(hold.statistics.srmChiSquare.isFinite())
        assertTrue(hold.statistics.srmChiSquare > RolloutGuardrailConfig.DEFAULT_SRM_THRESHOLD)
    }

    @Test
    fun holdsOnSampleRatioMismatchAndNeverHaltsBrokenSplit() {
        val evaluator = SequentialRolloutEvaluator(
            RolloutGuardrailConfig(alpha = 0.01, tau = 0.05, expectedCandidateShare = 0.5),
        )
        val brokenSplitWithHighCandidateErrors = RolloutObservation(
            metricName = "http.error_rate",
            candidateDigest = "sha256:broken-split",
            baselineSamples = 1_400,
            baselineFailures = 5,
            candidateSamples = 600,
            candidateFailures = 150,
        )

        val decision = assertIs<RolloutDecision.SrmHold>(evaluator.evaluate(brokenSplitWithHighCandidateErrors))
        assertTrue(decision.statistics.srmChiSquare > RolloutGuardrailConfig.DEFAULT_SRM_THRESHOLD)
        assertEquals(0.5, decision.expectedCandidateShare)
        assertEquals(0.3, decision.observedCandidateShare)
    }

    @Test
    fun rootCausePacketEnforces3072ByteCapAndScrubsAllPii() {
        val piiLadenPacket = RootCausePacket(
            trigger = "msprt_regression_halt",
            candidateDigest = "sha256:abc123",
            metricName = "checkout.error_rate",
            thetaHat = 0.08,
            likelihoodRatio = 12_345.0,
            alpha = 0.01,
            baselineSamples = 2_000,
            candidateSamples = 2_000,
            blastRadius = BlastRadius(
                affectedRoutes = (1..25).map { "/users/alice$it@example.com/orders/192.168.1.$it/" + "z".repeat(80) },
                affectedTenantsCount = 42,
                trafficSharePercent = 25.0,
                estimatedImpactedRequests = 160,
            ),
            suspects = (1..12).map { idx ->
                RankedSuspect(
                    id = "suspect-$idx",
                    kind = "deploy",
                    score = idx.toDouble(),
                    summary = "Failed for bob@corp.io token=rkt_supersecret123456 " +
                        "Bearer eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiIxIn0.sig123456789 " +
                        "ip 10.0.0.$idx phone 415-555-1234 ssn 123-45-6789 password=hunter2 " + "a".repeat(250),
                    evidenceDigest = "sha256:${"f".repeat(64)}",
                )
            },
            evidenceDigests = (1..25).map { "sha256:${it.toString().padStart(64, '0')}" },
        )

        val encoded = piiLadenPacket.encodeBounded()
        assertTrue(
            encoded.encodeToByteArray().size <= RootCausePacket.MAX_PACKET_BYTES,
            "packet exceeded 3,072 bytes: ${encoded.encodeToByteArray().size}",
        )
        assertFalse(PiiScrubber.containsPii(encoded), "encoded packet must contain zero PII: $encoded")
        assertFalse("bob@corp.io" in encoded)
        assertFalse("alice1@example.com" in encoded)
        assertFalse("rkt_supersecret123456" in encoded)
        assertFalse("123-45-6789" in encoded)
        assertFalse("hunter2" in encoded)
        assertTrue("[REDACTED]" in encoded)
    }

    private fun errorRate(
        baselineFailures: Long,
        baselineSamples: Long,
        candidateFailures: Long,
        candidateSamples: Long,
    ) = RolloutObservation(
        metricName = "http.error_rate",
        candidateDigest = "sha256:candidate",
        baselineSamples = baselineSamples,
        baselineFailures = baselineFailures,
        candidateSamples = candidateSamples,
        candidateFailures = candidateFailures,
    )

    /** ln B(1/2 + S, 1/2 + n - S) - ln B(1/2, 1/2), exact by Gamma(k + 1/2) = Gamma(1/2) (1/2)(3/2)...(k - 1/2). */
    private fun lnJeffreysEvidence(failures: Long, samples: Long): Double =
        lnHalfIntegerProduct(failures) + lnHalfIntegerProduct(samples - failures) -
            (1..samples).sumOf { ln(it.toDouble()) }

    private fun lnHalfIntegerProduct(count: Long): Double = (1..count).sumOf { ln(it - 0.5) }

    private fun lnLikelihood(failures: Long, samples: Long, rate: Double): Double =
        failures * ln(rate) + (samples - failures) * ln1p(-rate)
}
