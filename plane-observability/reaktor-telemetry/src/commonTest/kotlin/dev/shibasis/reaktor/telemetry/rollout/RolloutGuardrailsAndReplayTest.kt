package dev.shibasis.reaktor.telemetry.rollout

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RolloutGuardrailsAndReplayTest {

    @Test
    fun holdsOnStaleTelemetryAndClockSkewWithoutHalting() {
        val evaluator = SequentialRolloutEvaluator(
            RolloutGuardrailConfig(
                expectedCandidateShare = 0.5,
                guardrails = MetricGuardrails(maxTelemetryAgeMillis = 180_000L, maxFutureSkewMillis = 60_000L),
            ),
        )
        val now = 1_800_000_000_000L
        val regressingButStale = observation(
            baselineSamples = 1_000,
            baselineFailures = 1,
            candidateSamples = 1_000,
            candidateFailures = 80,
            observedAtEpochMillis = now - 240_000L,
        )
        val stale = assertIs<RolloutDecision.StaleHold>(evaluator.evaluate(regressingButStale, now))
        assertEquals("telemetry_age_exceeded", stale.reason)

        val futureSkew = regressingButStale.copy(observedAtEpochMillis = now + 120_000L)
        val skewed = assertIs<RolloutDecision.StaleHold>(evaluator.evaluate(futureSkew, now))
        assertEquals("telemetry_clock_skew", skewed.reason)

        val flaggedStale = regressingButStale.copy(
            observedAtEpochMillis = now - 5_000L,
            signals = RolloutMetricSignals(telemetryStale = true, staleReason = "clickhouse_stale"),
        )
        val flagged = assertIs<RolloutDecision.StaleHold>(evaluator.evaluate(flaggedStale, now))
        assertEquals("clickhouse_stale", flagged.reason)
    }

    @Test
    fun haltsOnP95LatencyRegressionAndBlocksAdvanceWhenElevated() {
        val evaluator = SequentialRolloutEvaluator(
            RolloutGuardrailConfig(alpha = 0.01, advanceDelta = 0.01, expectedCandidateShare = 0.5),
        )
        val now = 1_800_000_000_000L

        val latencySpike = observation(
            baselineSamples = 1_500,
            baselineFailures = 1,
            candidateSamples = 1_500,
            candidateFailures = 1,
            observedAtEpochMillis = now - 5_000L,
            signals = RolloutMetricSignals(
                latency = ContinuousMetricPair("http.p95_latency_ms", baselineP95Ms = 120.0, candidateP95Ms = 260.0),
            ),
        )
        val halt = assertIs<RolloutDecision.Halt>(evaluator.evaluate(latencySpike, now))
        assertEquals("latency_p95_regression_halt", halt.packet.trigger)
        assertEquals("http.p95_latency_ms", halt.packet.metricName)
        assertTrue(halt.encodedPacketJson.encodeToByteArray().size <= RootCausePacket.MAX_PACKET_BYTES)
        assertFalse(PiiScrubber.containsPii(halt.encodedPacketJson))

        val tinyJitter = latencySpike.copy(
            signals = RolloutMetricSignals(
                latency = ContinuousMetricPair("http.p95_latency_ms", baselineP95Ms = 10.0, candidateP95Ms = 20.0),
            ),
        )
        assertIs<RolloutDecision.Advance>(evaluator.evaluate(tinyJitter, now))

        val moderatelyElevated = latencySpike.copy(
            signals = RolloutMetricSignals(
                latency = ContinuousMetricPair("http.p95_latency_ms", baselineP95Ms = 120.0, candidateP95Ms = 160.0),
            ),
        )
        val holdBack = assertIs<RolloutDecision.Continue>(evaluator.evaluate(moderatelyElevated, now))
        assertEquals("http.p95_latency_ms_elevated", holdBack.reason)
    }

    @Test
    fun haltsOnCpuP95RegressionHardCeilingAndExceptionSpike() {
        val evaluator = SequentialRolloutEvaluator(
            RolloutGuardrailConfig(
                alpha = 0.01,
                advanceDelta = 0.01,
                expectedCandidateShare = 0.5,
                guardrails = MetricGuardrails(
                    cpu = TailMetricGuardrail.Cpu.copy(hardCeilingMs = 50.0),
                ),
            ),
        )
        val now = 1_800_000_000_000L

        val cpuSpike = observation(
            baselineSamples = 1_500,
            baselineFailures = 0,
            candidateSamples = 1_500,
            candidateFailures = 0,
            observedAtEpochMillis = now - 2_000L,
            signals = RolloutMetricSignals(
                latency = ContinuousMetricPair("http.p95_latency_ms", baselineP95Ms = 90.0, candidateP95Ms = 92.0),
                cpu = ContinuousMetricPair("runtime.cpu_p95_ms", baselineP95Ms = 5.0, candidateP95Ms = 15.0),
            ),
        )
        val cpuHalt = assertIs<RolloutDecision.Halt>(evaluator.evaluate(cpuSpike, now))
        assertEquals("cpu_p95_regression_halt", cpuHalt.packet.trigger)
        assertEquals("runtime.cpu_p95_ms", cpuHalt.packet.metricName)

        val ceilingBreach = cpuSpike.copy(
            signals = RolloutMetricSignals(
                cpu = ContinuousMetricPair("runtime.cpu_p95_ms", baselineP95Ms = 45.0, candidateP95Ms = 52.0),
            ),
        )
        val ceilingHalt = assertIs<RolloutDecision.Halt>(evaluator.evaluate(ceilingBreach, now))
        assertEquals("cpu_p95_regression_halt", ceilingHalt.packet.trigger)

        val exceptionBurst = observation(
            baselineSamples = 1_500,
            baselineFailures = 1,
            candidateSamples = 1_500,
            candidateFailures = 1,
            observedAtEpochMillis = now - 2_000L,
            signals = RolloutMetricSignals(baselineExceptions = 0, candidateExceptions = 8),
        )
        val excHalt = assertIs<RolloutDecision.Halt>(evaluator.evaluate(exceptionBurst, now))
        assertEquals("exception_rate_regression_halt", excHalt.packet.trigger)
    }

    @Test
    fun stickySessionLatchesHaltWhileTemporaryHoldsRecoverCleanly() {
        val evaluator = SequentialRolloutEvaluator(
            RolloutGuardrailConfig(alpha = 0.01, advanceDelta = 0.01, expectedCandidateShare = 0.5),
        )
        val t0 = 1_800_000_000_000L

        val recoverSession = StickyRolloutSession(evaluator)
        val recoveryTranscript = recoverSession.replay(
            listOf(
                observation(500, 0, 500, 0, observedAtEpochMillis = t0 - 300_000L) to t0,
                observation(1_400, 1, 600, 40, observedAtEpochMillis = t0 + 10_000L) to (t0 + 15_000L),
                observation(60, 0, 60, 0, observedAtEpochMillis = t0 + 25_000L) to (t0 + 30_000L),
                observation(1_500, 1, 1_500, 1, observedAtEpochMillis = t0 + 40_000L) to (t0 + 45_000L),
            ),
        )
        assertEquals(RolloutPhase.Advanced, recoveryTranscript.finalPhase)
        assertNull(recoveryTranscript.haltedAtStep)
        assertEquals(1, recoveryTranscript.staleHoldCount)
        assertEquals(1, recoveryTranscript.srmHoldCount)
        assertEquals(1, recoveryTranscript.advanceCount)

        val haltSession = StickyRolloutSession(evaluator)
        val haltTranscript = haltSession.replay(
            listOf(
                observation(60, 0, 60, 0, observedAtEpochMillis = t0) to (t0 + 5_000L),
                observation(1_000, 5, 1_000, 55, observedAtEpochMillis = t0 + 20_000L) to (t0 + 25_000L),
                observation(2_000, 1, 2_000, 0, observedAtEpochMillis = t0 + 40_000L) to (t0 + 45_000L),
                observation(1_600, 0, 400, 0, observedAtEpochMillis = t0 + 60_000L) to (t0 + 65_000L),
            ),
        )
        assertEquals(RolloutPhase.Halted, haltTranscript.finalPhase)
        assertEquals(1, haltTranscript.haltedAtStep)
        assertNotNull(haltTranscript.haltDecision)
        assertFalse(haltTranscript.steps[1].stickyFromPriorHalt)
        assertTrue(haltTranscript.steps[2].stickyFromPriorHalt)
        assertTrue(haltTranscript.steps[3].stickyFromPriorHalt)
        assertEquals(haltTranscript.steps[1].decision, haltTranscript.steps[2].decision)
        assertEquals(haltTranscript.steps[1].decision, haltTranscript.steps[3].decision)
    }

    @Test
    fun adversarialMultibyteAndAuthHeaderRedactionStaysBoundedTo3072Bytes() {
        val header = "Authorization: Bearer opaqueSecretValue123456789 Basic dXNlcjpwYXNzMTIzNDU2 " +
            "AKIAIOSFODNN7EXAMPLE -----BEGIN PRIVATE KEY-----"
        val multibyteRoutes = (1..25).map { idx -> "/🚀日本語ルート/$idx/$header/" + "あ".repeat(40) }
        val packet = RootCausePacket(
            trigger = "latency_p95_regression_halt",
            candidateDigest = "sha256:${"a".repeat(64)}",
            metricName = "http.p95_latency_ms",
            thetaHat = 145.0,
            likelihoodRatio = 250.0,
            alpha = 0.01,
            baselineSamples = 2_000,
            candidateSamples = 2_000,
            blastRadius = BlastRadius(
                affectedRoutes = multibyteRoutes,
                affectedTenantsCount = 19,
                trafficSharePercent = 25.0,
                estimatedImpactedRequests = 400,
            ),
            suspects = emptyList(),
            evidenceDigests = (1..25).map { idx -> "trace:${idx.toString().padStart(32, '0')}/あ".repeat(2) },
        )
        val encoded = packet.encodeBounded()
        assertTrue(encoded.encodeToByteArray().size <= RootCausePacket.MAX_PACKET_BYTES)
        assertFalse(PiiScrubber.containsPii(encoded))
        assertFalse("opaqueSecretValue123456789" in encoded)
        assertFalse("dXNlcjpwYXNzMTIzNDU2" in encoded)
        assertFalse("AKIAIOSFODNN7EXAMPLE" in encoded)
        assertFalse("BEGIN PRIVATE KEY" in encoded)
    }

    private fun observation(
        baselineSamples: Long,
        baselineFailures: Long,
        candidateSamples: Long,
        candidateFailures: Long,
        observedAtEpochMillis: Long? = null,
        signals: RolloutMetricSignals = RolloutMetricSignals(),
    ): RolloutObservation = RolloutObservation(
        metricName = "http.error_rate",
        candidateDigest = "sha256:cand-rollout-test",
        baselineSamples = baselineSamples,
        baselineFailures = baselineFailures,
        candidateSamples = candidateSamples,
        candidateFailures = candidateFailures,
        observedAtEpochMillis = observedAtEpochMillis,
        signals = signals,
    )
}
