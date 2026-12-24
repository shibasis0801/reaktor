package dev.shibasis.reaktor.telemetry.rollout

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.sqrt

data class RolloutGuardrailConfig(
    val alpha: Double = 0.01,
    val tau: Double = 0.05,
    val advanceDelta: Double = 0.01,
    val expectedCandidateShare: Double = 0.5,
    val srmChiSquareThreshold: Double = DEFAULT_SRM_THRESHOLD,
    val minSamplesPerArm: Long = 100L,
    val guardrails: MetricGuardrails = MetricGuardrails(),
) {
    init {
        require(alpha > 0.0 && alpha < 1.0) { "alpha must be in (0, 1)" }
        require(tau > 0.0 && tau.isFinite()) { "tau must be finite and positive" }
        require(advanceDelta > 0.0 && advanceDelta.isFinite()) { "advanceDelta must be finite and positive" }
        require(expectedCandidateShare > 0.0 && expectedCandidateShare < 1.0) {
            "expectedCandidateShare must be in (0, 1)"
        }
        require(srmChiSquareThreshold > 0.0 && srmChiSquareThreshold.isFinite()) {
            "srmChiSquareThreshold must be positive"
        }
        require(minSamplesPerArm > 0L) { "minSamplesPerArm must be positive" }
    }

    companion object {
        const val DEFAULT_SRM_THRESHOLD: Double = 10.83
    }
}

data class RolloutObservation(
    val metricName: String,
    val candidateDigest: String,
    val baselineSamples: Long,
    val baselineFailures: Long,
    val candidateSamples: Long,
    val candidateFailures: Long,
    val blastRadius: BlastRadius = BlastRadius(),
    val suspects: List<RankedSuspect> = emptyList(),
    val evidenceDigests: List<String> = emptyList(),
    val observedAtEpochMillis: Long? = null,
    val signals: RolloutMetricSignals = RolloutMetricSignals(),
) {
    init {
        require(baselineSamples >= 0L && candidateSamples >= 0L) { "sample counts must be non-negative" }
        require(baselineFailures in 0L..baselineSamples) { "baselineFailures out of bounds" }
        require(candidateFailures in 0L..candidateSamples) { "candidateFailures out of bounds" }
    }
}

/** Bounds on one arm's failure rate that hold at every sample size at once, with the stated coverage. */
data class FailureRateBounds(val lower: Double, val upper: Double) {
    companion object {
        val Unknown: FailureRateBounds = FailureRateBounds(0.0, 1.0)
    }
}

data class SequentialStatistics(
    val baselineRate: Double,
    val candidateRate: Double,
    val thetaHat: Double,
    val variance: Double,
    val logLikelihoodRatio: Double,
    val likelihoodRatio: Double,
    val confidenceHalfWidth: Double,
    val srmChiSquare: Double,
    val baselineBounds: FailureRateBounds = FailureRateBounds.Unknown,
    val candidateBounds: FailureRateBounds = FailureRateBounds.Unknown,
    val continuousChecks: List<MetricCheckResult> = emptyList(),
) {
    /** The largest regression both arms' bounds still allow. */
    val worstCaseRegression: Double get() = candidateBounds.upper - baselineBounds.lower
}

sealed interface RolloutDecision {
    val statistics: SequentialStatistics

    data class Halt(
        override val statistics: SequentialStatistics,
        val packet: RootCausePacket,
        val encodedPacketJson: String,
    ) : RolloutDecision

    data class Advance(
        override val statistics: SequentialStatistics,
    ) : RolloutDecision

    data class SrmHold(
        override val statistics: SequentialStatistics,
        val expectedCandidateShare: Double,
        val observedCandidateShare: Double,
    ) : RolloutDecision

    data class StaleHold(
        override val statistics: SequentialStatistics,
        val observedAtEpochMillis: Long?,
        val nowEpochMillis: Long,
        val maxAgeMillis: Long,
        val reason: String,
    ) : RolloutDecision

    data class Continue(
        override val statistics: SequentialStatistics,
        val reason: String,
    ) : RolloutDecision
}

/**
 * Always-Valid Sequential Rollout Guardrails (mSPRT + Sample Ratio Mismatch + Stale + Tail Latency/CPU).
 *
 * Precedence:
 * 1. **Stale Hold** iff telemetry is flagged stale or exceeds max age/skew (hold, never auto-halt).
 * 2. **SRM Hold** iff chi-square > 10.83 (broken split — hold, never auto-halt).
 * 3. **Halt** iff error-rate mSPRT crosses 1 / alpha, exception-rate breaches guardrails, or P95 latency/CPU
 *    regresses past configured guardrails (emits <=3,072-byte PII-free [RootCausePacket]).
 * 4. **Advance** iff candidate.upper - baseline.lower < delta (with sufficient samples per arm and no elevated
 *    tail/exception checks), where each bound is an anytime-valid Bernoulli confidence sequence at alpha / 2.
 * 5. **Continue** otherwise.
 */
class SequentialRolloutEvaluator(
    private val config: RolloutGuardrailConfig = RolloutGuardrailConfig(),
) {
    fun evaluate(observation: RolloutObservation): RolloutDecision =
        evaluate(observation, nowEpochMillis = null)

    fun evaluate(observation: RolloutObservation, nowEpochMillis: Long?): RolloutDecision {
        val total = observation.baselineSamples.toDouble() + observation.candidateSamples.toDouble()
        val srmChiSquare = computeSrmChiSquare(observation.baselineSamples, observation.candidateSamples)
        val hasBothArms = observation.baselineSamples > 0L && observation.candidateSamples > 0L
        val stats = if (hasBothArms) computeStatistics(observation, srmChiSquare) else emptyStatistics(srmChiSquare)

        staleReason(observation, nowEpochMillis)?.let { reason ->
            return RolloutDecision.StaleHold(
                statistics = stats,
                observedAtEpochMillis = observation.observedAtEpochMillis,
                nowEpochMillis = nowEpochMillis ?: 0L,
                maxAgeMillis = config.guardrails.maxTelemetryAgeMillis,
                reason = reason,
            )
        }
        if (total > 0.0 && srmChiSquare > config.srmChiSquareThreshold) {
            return RolloutDecision.SrmHold(
                statistics = stats,
                expectedCandidateShare = config.expectedCandidateShare,
                observedCandidateShare = observation.candidateSamples.toDouble() / total,
            )
        }
        if (!hasBothArms) return RolloutDecision.Continue(stats, "awaiting_both_arms")
        return evaluateHealthySplit(observation, stats)
    }

    private fun evaluateHealthySplit(observation: RolloutObservation, stats: SequentialStatistics): RolloutDecision {
        val haltThresholdLog = ln(1.0 / config.alpha)
        if (stats.thetaHat > 0.0 && stats.logLikelihoodRatio >= haltThresholdLog) {
            val packet = buildRootCausePacket(observation, stats)
            return RolloutDecision.Halt(stats, packet, packet.encodeBounded())
        }
        stats.continuousChecks.firstOrNull { it.verdict == MetricCheckVerdict.Halt }?.let { check ->
            val packet = buildContinuousHaltPacket(observation, check)
            return RolloutDecision.Halt(stats, packet, packet.encodeBounded())
        }
        if (observation.baselineSamples < config.minSamplesPerArm ||
            observation.candidateSamples < config.minSamplesPerArm
        ) {
            return RolloutDecision.Continue(stats, "insufficient_samples")
        }
        stats.continuousChecks.firstOrNull { it.verdict != MetricCheckVerdict.Healthy }?.let { check ->
            return RolloutDecision.Continue(stats, check.reason)
        }
        if (stats.worstCaseRegression < config.advanceDelta) {
            return RolloutDecision.Advance(stats)
        }
        return RolloutDecision.Continue(stats, "inconclusive")
    }

    private fun staleReason(observation: RolloutObservation, nowEpochMillis: Long?): String? {
        if (observation.signals.telemetryStale) {
            return observation.signals.staleReason ?: "telemetry_stale"
        }
        val observedAt = observation.observedAtEpochMillis ?: return null
        val now = nowEpochMillis ?: return null
        val age = now - observedAt
        return when {
            age > config.guardrails.maxTelemetryAgeMillis -> "telemetry_age_exceeded"
            age < -config.guardrails.maxFutureSkewMillis -> "telemetry_clock_skew"
            else -> null
        }
    }

    private fun emptyStatistics(srmChiSquare: Double): SequentialStatistics =
        SequentialStatistics(0.0, 0.0, 0.0, 0.0, 0.0, 1.0, Double.POSITIVE_INFINITY, srmChiSquare)

    private fun computeStatistics(observation: RolloutObservation, srmChiSquare: Double): SequentialStatistics {
        val nb = observation.baselineSamples.toDouble()
        val nc = observation.candidateSamples.toDouble()
        val pb = observation.baselineFailures.toDouble() / nb
        val pc = observation.candidateFailures.toDouble() / nc
        val thetaHat = pc - pb
        val rawVariance = (pb * (1.0 - pb)) / nb + (pc * (1.0 - pc)) / nc
        val variance = if (rawVariance > 0.0) rawVariance else continuityVariance(nb, nc)
        val tau2 = config.tau * config.tau
        val denom = variance + tau2
        val logLambda = 0.5 * ln(variance / denom) + (tau2 * thetaHat * thetaHat) / (2.0 * variance * denom)
        val lambda = if (logLambda > 700.0) Double.POSITIVE_INFINITY else exp(logLambda)
        val halfWidth = computeHalfWidth(variance, tau2, denom)
        val armAlpha = config.alpha / 2.0
        return SequentialStatistics(
            baselineRate = pb,
            candidateRate = pc,
            thetaHat = thetaHat,
            variance = variance,
            logLikelihoodRatio = logLambda,
            likelihoodRatio = lambda,
            confidenceHalfWidth = halfWidth,
            srmChiSquare = srmChiSquare,
            baselineBounds = BernoulliConfidenceSequence.bounds(
                observation.baselineFailures,
                observation.baselineSamples,
                armAlpha,
            ),
            candidateBounds = BernoulliConfidenceSequence.bounds(
                observation.candidateFailures,
                observation.candidateSamples,
                armAlpha,
            ),
            continuousChecks = evaluateContinuousChecks(observation),
        )
    }

    private fun evaluateContinuousChecks(observation: RolloutObservation): List<MetricCheckResult> = buildList {
        ContinuousGuardrailEvaluator.evaluateExceptions(observation, config.guardrails, config.alpha, config.tau)
            ?.let(::add)
        val samples = observation.baselineSamples to observation.candidateSamples
        observation.signals.latency?.let { pair ->
            add(
                ContinuousGuardrailEvaluator.evaluateTail(
                    pair = pair,
                    guardrail = config.guardrails.latency,
                    trigger = "latency_p95_regression_halt",
                    samples = samples,
                    alpha = config.alpha,
                ),
            )
        }
        observation.signals.cpu?.let { pair ->
            add(
                ContinuousGuardrailEvaluator.evaluateTail(
                    pair = pair,
                    guardrail = config.guardrails.cpu,
                    trigger = "cpu_p95_regression_halt",
                    samples = samples,
                    alpha = config.alpha,
                ),
            )
        }
    }

    private fun computeHalfWidth(variance: Double, tau2: Double, variancePlusTau2: Double): Double {
        val logTerm = ln(variancePlusTau2 / (config.alpha * config.alpha * variance))
        if (logTerm <= 0.0) return 0.0
        return sqrt((variance * variancePlusTau2 / tau2) * logTerm)
    }

    private fun continuityVariance(nb: Double, nc: Double): Double {
        val pbSmooth = 0.5 / (nb + 1.0)
        val pcSmooth = 0.5 / (nc + 1.0)
        return (pbSmooth * (1.0 - pbSmooth)) / nb + (pcSmooth * (1.0 - pcSmooth)) / nc
    }

    private fun computeSrmChiSquare(baselineSamples: Long, candidateSamples: Long): Double {
        val total = baselineSamples.toDouble() + candidateSamples.toDouble()
        if (total <= 0.0) return 0.0
        val expectedCandidate = total * config.expectedCandidateShare
        val expectedBaseline = total * (1.0 - config.expectedCandidateShare)
        val diffBaseline = baselineSamples.toDouble() - expectedBaseline
        val diffCandidate = candidateSamples.toDouble() - expectedCandidate
        return (diffBaseline * diffBaseline) / expectedBaseline + (diffCandidate * diffCandidate) / expectedCandidate
    }

    private fun buildRootCausePacket(
        observation: RolloutObservation,
        stats: SequentialStatistics,
    ): RootCausePacket {
        val boundedLambda = if (stats.likelihoodRatio.isFinite()) stats.likelihoodRatio else 1e300
        return RootCausePacket(
            trigger = "msprt_regression_halt",
            candidateDigest = observation.candidateDigest,
            metricName = observation.metricName,
            thetaHat = stats.thetaHat,
            likelihoodRatio = boundedLambda,
            alpha = config.alpha,
            baselineSamples = observation.baselineSamples,
            candidateSamples = observation.candidateSamples,
            blastRadius = observation.blastRadius,
            suspects = observation.suspects,
            evidenceDigests = observation.evidenceDigests,
        ).scrubbed()
    }

    private fun buildContinuousHaltPacket(
        observation: RolloutObservation,
        check: MetricCheckResult,
    ): RootCausePacket {
        val rawLambda = if (check.logLikelihoodRatio > 700.0) {
            Double.POSITIVE_INFINITY
        } else {
            exp(check.logLikelihoodRatio)
        }
        val boundedLambda = if (rawLambda.isFinite()) rawLambda else 1e300
        return RootCausePacket(
            trigger = check.trigger,
            candidateDigest = observation.candidateDigest,
            metricName = check.metricName,
            thetaHat = check.delta,
            likelihoodRatio = boundedLambda,
            alpha = config.alpha,
            baselineSamples = observation.baselineSamples,
            candidateSamples = observation.candidateSamples,
            blastRadius = observation.blastRadius,
            suspects = observation.suspects,
            evidenceDigests = observation.evidenceDigests,
        ).scrubbed()
    }
}

/**
 * Robbins' beta-binomial mixture confidence sequence for a failure rate. Under the true rate p,
 * B(a + S, b + n - S) / (B(a, b) p^S (1 - p)^(n - S)) is a nonnegative martingale that starts at one, so by
 * Ville's inequality the rates that keep it below 1 / alpha cover p at every n at once with probability
 * 1 - alpha. It tightens with the observed rate, so rare failures get narrow bounds where a sub-Gaussian
 * bound would not. The prior is Jeffreys' Beta(1/2, 1/2).
 */
internal object BernoulliConfidenceSequence {
    private const val PRIOR = 0.5
    private const val BISECTIONS = 200

    fun bounds(failures: Long, samples: Long, alpha: Double): FailureRateBounds {
        require(alpha > 0.0 && alpha < 1.0) { "alpha must be in (0, 1)" }
        require(failures in 0L..samples) { "failures out of bounds" }
        if (samples == 0L) return FailureRateBounds.Unknown
        val hits = failures.toDouble()
        val misses = samples.toDouble() - hits
        val floor = lnBeta(PRIOR + hits, PRIOR + misses) - lnBeta(PRIOR, PRIOR) - ln(1.0 / alpha)
        val inside = { rate: Double -> logLikelihood(hits, misses, rate) > floor }
        val estimate = hits / samples.toDouble()
        return FailureRateBounds(
            lower = if (failures == 0L) 0.0 else edge(inside, outside = 0.0, within = estimate),
            upper = if (failures == samples) 1.0 else edge(inside, outside = 1.0, within = estimate),
        )
    }

    private fun logLikelihood(hits: Double, misses: Double, rate: Double): Double =
        (if (hits > 0.0) hits * ln(rate) else 0.0) + (if (misses > 0.0) misses * ln1p(-rate) else 0.0)

    /** The rate where [inside] turns false between [within] and [outside], rounded outward so it never narrows. */
    private fun edge(inside: (Double) -> Boolean, outside: Double, within: Double): Double {
        var out = outside
        var inn = within
        repeat(BISECTIONS) {
            val middle = (out + inn) / 2.0
            if (inside(middle)) inn = middle else out = middle
        }
        return out
    }

    private fun lnBeta(a: Double, b: Double): Double = lnGamma(a) + lnGamma(b) - lnGamma(a + b)

    /** Lanczos (g = 7, n = 9) for arguments of at least one half, accurate to about 1e-13 here. */
    private fun lnGamma(x: Double): Double {
        val shifted = x - 1.0
        var series = LANCZOS[0]
        for (index in 1 until LANCZOS.size) series += LANCZOS[index] / (shifted + index)
        val t = shifted + LANCZOS_G + 0.5
        return HALF_LN_TWO_PI + (shifted + 0.5) * ln(t) - t + ln(series)
    }

    private const val LANCZOS_G = 7.0
    private const val HALF_LN_TWO_PI = 0.9189385332046727
    private val LANCZOS = doubleArrayOf(
        0.99999999999980993,
        676.5203681218851,
        -1259.1392167224028,
        771.32342877765313,
        -176.61502916214059,
        12.507343278686905,
        -0.13857109526572012,
        9.9843695780195716e-6,
        1.5056327351493116e-7,
    )
}
