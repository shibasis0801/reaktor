package dev.shibasis.reaktor.performance

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WilsonQualificationGateTest {
    @Test
    fun standardNormalQuantileMatchesReferenceValuesAcrossTails() {
        assertEquals(0.0, WilsonQualificationGate.standardNormalQuantile(0.5), 1e-9)
        assertTrue(abs(WilsonQualificationGate.standardNormalQuantile(0.95) - 1.6448536269514722) < 1e-7)
        assertTrue(abs(WilsonQualificationGate.standardNormalQuantile(0.975) - 1.959963984540054) < 1e-7)
        assertTrue(abs(WilsonQualificationGate.standardNormalQuantile(0.995) - 2.5758293035489004) < 1e-7)
        assertTrue(abs(WilsonQualificationGate.standardNormalQuantile(0.025) + 1.959963984540054) < 1e-7)
        assertTrue(abs(WilsonQualificationGate.standardNormalQuantile(0.005) + 2.5758293035489004) < 1e-7)
    }

    @Test
    fun qualifiesHighPassRateWithAdequateSampleSize() {
        val gate = WilsonQualificationGate(
            WilsonQualificationConfig(
                requiredSuites = setOf("coding", "reasoning"),
                minPassRate = 0.80,
                confidenceLevel = 0.95,
                minTrials = 10,
            ),
        )
        val decision = gate.evaluate(
            listOf(
                EvalTrialSeries("coding", successes = 47, trials = 50),
                EvalTrialSeries.fromOutcomes("reasoning", List(48) { true } + List(2) { false }),
            ),
        )

        assertTrue(decision.passed)
        assertEquals(0.95, decision.confidenceLevel)
        assertEquals(0.80, decision.minPassRate)
        assertEquals(2, decision.verdicts.size)
        val coding = assertIs<WilsonSuiteVerdict.Qualified>(decision.verdicts.first { it.suite == "coding" })
        assertTrue(coding.lowerBound >= 0.80, "expected Wilson lower bound >= 0.80, got ${coding.lowerBound}")
        assertTrue(coding.upperBound > coding.observedPassRate)
    }

    @Test
    fun rejectsRawPassRateAboveThresholdWhenWilsonLowerBoundFallsShort() {
        // 17/20 = 85% observed, but 95% Wilson lower bound is ~0.640 < 0.80.
        val gate = WilsonQualificationGate(
            WilsonQualificationConfig(
                requiredSuites = setOf("small_sample"),
                minPassRate = 0.80,
                confidenceLevel = 0.95,
                minTrials = 10,
            ),
        )
        val decision = gate.evaluate(listOf(EvalTrialSeries("small_sample", successes = 17, trials = 20)))

        assertFalse(decision.passed)
        val verdict = assertIs<WilsonSuiteVerdict.BelowThreshold>(decision.verdicts.single())
        assertEquals(0.85, verdict.observedPassRate, 1e-9)
        assertTrue(verdict.lowerBound < 0.80, "expected Wilson lower bound < 0.80, got ${verdict.lowerBound}")
    }

    @Test
    fun stricterConfidenceLevelTightensWilsonLowerBound() {
        val ci90 = WilsonQualificationGate.wilsonInterval(successes = 45, trials = 50, confidenceLevel = 0.90)
        val ci95 = WilsonQualificationGate.wilsonInterval(successes = 45, trials = 50, confidenceLevel = 0.95)
        val ci99 = WilsonQualificationGate.wilsonInterval(successes = 45, trials = 50, confidenceLevel = 0.99)

        assertTrue(ci99.lower < ci95.lower && ci95.lower < ci90.lower)
        assertTrue(ci99.upper > ci95.upper && ci95.upper > ci90.upper)
    }

    @Test
    fun failsClosedOnEmptyMissingInsufficientDuplicateAndInvalidSeries() {
        assertFalse(WilsonQualificationGate().evaluate(emptyList()).passed)

        val gate = WilsonQualificationGate(
            WilsonQualificationConfig(
                requiredSuites = setOf("missing_suite", "too_few", "dup_suite"),
                minPassRate = 0.70,
                confidenceLevel = 0.95,
                minTrials = 10,
            ),
        )
        val decision = gate.evaluate(
            listOf(
                EvalTrialSeries("too_few", successes = 9, trials = 9),
                EvalTrialSeries("dup_suite", successes = 19, trials = 20),
                EvalTrialSeries("dup_suite", successes = 20, trials = 20),
                EvalTrialSeries("bad_counts", successes = 12, trials = 10),
                EvalTrialSeries("   ", successes = 10, trials = 10),
            ),
        )

        assertFalse(decision.passed)
        assertEquals(5, decision.failures.size)
        assertIs<WilsonSuiteVerdict.MissingRequiredSuite>(decision.verdicts.first { it.suite == "missing_suite" })
        assertIs<WilsonSuiteVerdict.InsufficientTrials>(decision.verdicts.first { it.suite == "too_few" })
        assertIs<WilsonSuiteVerdict.InvalidCounts>(decision.verdicts.first { it.suite == "dup_suite" })
        assertIs<WilsonSuiteVerdict.InvalidCounts>(decision.verdicts.first { it.suite == "bad_counts" })
        assertIs<WilsonSuiteVerdict.InvalidCounts>(decision.verdicts.first { it.suite == "   " })
    }

    @Test
    fun rejectsInvalidConfigBounds() {
        assertFailsWith<IllegalArgumentException> { WilsonQualificationConfig(minPassRate = 0.0) }
        assertFailsWith<IllegalArgumentException> { WilsonQualificationConfig(minPassRate = 1.1) }
        assertFailsWith<IllegalArgumentException> { WilsonQualificationConfig(confidenceLevel = 1.0) }
        assertFailsWith<IllegalArgumentException> { WilsonQualificationConfig(minTrials = 0) }
    }
}
