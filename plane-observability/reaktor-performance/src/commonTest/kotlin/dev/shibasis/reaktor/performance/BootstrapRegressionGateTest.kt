package dev.shibasis.reaktor.performance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BootstrapRegressionGateTest {

    @Test
    fun passesWhenInterleavedCandidateStaysWithinFivePercentTolerance() {
        val pairs = listOf(
            100.0 to 101.0,
            102.0 to 103.0,
            99.0 to 100.5,
            101.0 to 102.0,
            98.5 to 100.0,
            100.5 to 101.5,
            103.0 to 102.5,
            99.5 to 101.0,
            101.5 to 102.0,
            100.0 to 101.0,
            102.0 to 101.5,
            99.0 to 100.5,
        )
        val gate = BootstrapRegressionGate(BootstrapGateConfig(requiredMetrics = setOf("p50_ms")))
        val decision = gate.evaluate(listOf(BenchmarkMetricSeries.fromInterleavedPairs("p50_ms", pairs)))

        assertTrue(decision.passed)
        val verdict = assertIs<MetricGateVerdict.Passed>(decision.verdicts.single())
        assertTrue(verdict.lowerBound95 <= 1.05)
        assertEquals(12, verdict.baselineCount)
        assertEquals(12, verdict.candidateCount)
    }

    @Test
    fun failsWhenBootstrap95LowerBoundExceedsTolerance() {
        val pairs = (0 until 15).map { idx ->
            val base = 100.0 + (idx % 3) * 0.5
            val cand = base * 1.12
            base to cand
        }
        val gate = BootstrapRegressionGate(BootstrapGateConfig(requiredMetrics = setOf("render_ms"), tolerance = 0.05))
        val decision = gate.evaluate(listOf(BenchmarkMetricSeries.fromInterleavedPairs("render_ms", pairs)))

        assertFalse(decision.passed)
        val verdict = assertIs<MetricGateVerdict.Regressed>(decision.verdicts.single())
        assertTrue(verdict.lowerBound95 > 1.05, "expected lowerBound95 > 1.05, got ${verdict.lowerBound95}")
        assertEquals(1.05, verdict.threshold)
    }

    @Test
    fun failsClosedOnFewerThanTenSamplesNonInterleavedOrderAndMissingRequiredMetrics() {
        val tooFew = BenchmarkMetricSeries.fromInterleavedPairs("too_few", (1..9).map { 10.0 to 10.0 })
        val blocked = BenchmarkMetricSeries(
            metric = "blocked",
            samples = List(12) { InterleavedSample(SampleArm.Baseline, 10.0) } +
                List(12) { InterleavedSample(SampleArm.Candidate, 10.0) },
        )
        val gate = BootstrapRegressionGate(
            BootstrapGateConfig(requiredMetrics = setOf("too_few", "blocked", "missing_required")),
        )
        val decision = gate.evaluate(listOf(tooFew, blocked))

        assertFalse(decision.passed)
        assertEquals(3, decision.failures.size)
        assertIs<MetricGateVerdict.NotInterleaved>(decision.verdicts.first { it.metric == "blocked" })
        assertIs<MetricGateVerdict.MissingRequiredMetric>(decision.verdicts.first { it.metric == "missing_required" })
        assertIs<MetricGateVerdict.InsufficientSamples>(decision.verdicts.first { it.metric == "too_few" })

        val emptyDecision = BootstrapRegressionGate().evaluate(emptyList())
        assertFalse(emptyDecision.passed, "empty benchmark input must fail closed")
    }

    @Test
    fun supportsHigherIsBetterMinDirectionAndCustomToleranceAndConfidence() {
        val throughputDrop = (0 until 15).map { idx ->
            val base = 1_000.0 + (idx % 3) * 2.0
            val cand = base * 0.88
            base to cand
        }
        val gate = BootstrapRegressionGate(
            BootstrapGateConfig(
                requiredMetrics = setOf("ops_per_sec"),
                tolerance = 0.05,
                confidenceLevel = 0.95,
            ),
        )
        val decision = gate.evaluate(
            listOf(
                BenchmarkMetricSeries.fromInterleavedPairs(
                    metric = "ops_per_sec",
                    pairs = throughputDrop,
                    direction = ReaktorPerformanceBudgetDirection.Min,
                ),
            ),
        )

        assertFalse(decision.passed)
        assertEquals(0.95, decision.confidenceLevel)
        assertEquals(0.05, decision.tolerance)
        val verdict = assertIs<MetricGateVerdict.Regressed>(decision.verdicts.single())
        assertEquals(0.95, verdict.threshold, 1e-9)
        assertTrue(verdict.upperBound95 < 0.95)
    }

    @Test
    fun failsClosedOnDuplicateBlankOrNonFiniteMetrics() {
        val validPairs = (0 until 10).map { 100.0 to 100.5 }
        val nonFinitePairs = (0 until 9).map { 100.0 to 100.5 } + (100.0 to Double.NaN)
        val gate = BootstrapRegressionGate(BootstrapGateConfig(requiredMetrics = setOf("dup_metric")))
        val decision = gate.evaluate(
            listOf(
                BenchmarkMetricSeries.fromInterleavedPairs("dup_metric", validPairs),
                BenchmarkMetricSeries.fromInterleavedPairs("dup_metric", validPairs),
                BenchmarkMetricSeries.fromInterleavedPairs("nan_metric", nonFinitePairs),
                BenchmarkMetricSeries.fromInterleavedPairs("  ", validPairs),
            ),
        )

        assertFalse(decision.passed)
        assertEquals(3, decision.failures.size)
        assertIs<MetricGateVerdict.InvalidValues>(decision.verdicts.first { it.metric == "dup_metric" })
        assertIs<MetricGateVerdict.InvalidValues>(decision.verdicts.first { it.metric == "nan_metric" })
        assertIs<MetricGateVerdict.InvalidValues>(decision.verdicts.first { it.metric == "  " })
    }
}
