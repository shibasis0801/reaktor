package dev.shibasis.reaktor.telemetry.rollout

import kotlinx.serialization.Serializable
import kotlin.math.ln

/**
 * Guardrail for a continuous tail metric (such as P95 latency or P95 CPU time).
 *
 * Requires both a relative ratio and an absolute millisecond delta to avoid false halts on tiny baselines,
 * unless [hardCeilingMs] is exceeded or an accompanying mean/variance Welch mSPRT crosses `1 / alpha`.
 */
@Serializable
data class TailMetricGuardrail(
    val maxRatio: Double,
    val minDeltaMs: Double,
    val advanceMaxRatio: Double = maxRatio,
    val advanceMaxDeltaMs: Double = minDeltaMs,
    val hardCeilingMs: Double? = null,
    val minSamplesPerArm: Long = 100L,
) {
    init {
        require(maxRatio > 1.0 && maxRatio.isFinite()) { "maxRatio must be finite and > 1.0" }
        require(minDeltaMs >= 0.0 && minDeltaMs.isFinite()) { "minDeltaMs must be finite and non-negative" }
        require(advanceMaxRatio >= 1.0 && advanceMaxRatio <= maxRatio) {
            "advanceMaxRatio must be in [1.0, maxRatio]"
        }
        require(advanceMaxDeltaMs >= 0.0 && advanceMaxDeltaMs <= minDeltaMs) {
            "advanceMaxDeltaMs must be in [0.0, minDeltaMs]"
        }
        require(hardCeilingMs == null || (hardCeilingMs > 0.0 && hardCeilingMs.isFinite())) {
            "hardCeilingMs must be finite and positive when set"
        }
        require(minSamplesPerArm > 0L) { "minSamplesPerArm must be positive" }
    }

    companion object {
        val Latency: TailMetricGuardrail = TailMetricGuardrail(
            maxRatio = 1.5,
            minDeltaMs = 50.0,
            advanceMaxRatio = 1.25,
            advanceMaxDeltaMs = 25.0,
            minSamplesPerArm = 100L,
        )

        val Cpu: TailMetricGuardrail = TailMetricGuardrail(
            maxRatio = 1.5,
            minDeltaMs = 5.0,
            advanceMaxRatio = 1.25,
            advanceMaxDeltaMs = 2.5,
            minSamplesPerArm = 100L,
        )
    }
}

@Serializable
data class ContinuousMetricPair(
    val metricName: String,
    val baselineP95Ms: Double,
    val candidateP95Ms: Double,
    val baselineMeanMs: Double? = null,
    val candidateMeanMs: Double? = null,
    val baselineVarianceMs2: Double? = null,
    val candidateVarianceMs2: Double? = null,
) {
    init {
        require(metricName.isNotBlank()) { "metricName must not be blank" }
    }
}

@Serializable
enum class MetricCheckVerdict {
    Healthy,
    InsufficientSamples,
    Elevated,
    Halt,
}

@Serializable
data class MetricCheckResult(
    val metricName: String,
    val trigger: String,
    val verdict: MetricCheckVerdict,
    val baselineValue: Double,
    val candidateValue: Double,
    val delta: Double,
    val ratio: Double,
    val logLikelihoodRatio: Double = 0.0,
    val reason: String,
)

@Serializable
data class RolloutMetricSignals(
    val baselineExceptions: Long = 0L,
    val candidateExceptions: Long = 0L,
    val latency: ContinuousMetricPair? = null,
    val cpu: ContinuousMetricPair? = null,
    val telemetryStale: Boolean = false,
    val staleReason: String? = null,
) {
    init {
        require(baselineExceptions >= 0L && candidateExceptions >= 0L) {
            "exception counts must be non-negative"
        }
    }
}

@Serializable
data class MetricGuardrails(
    val maxTelemetryAgeMillis: Long = DEFAULT_MAX_TELEMETRY_AGE_MILLIS,
    val maxFutureSkewMillis: Long = DEFAULT_MAX_FUTURE_SKEW_MILLIS,
    val latency: TailMetricGuardrail = TailMetricGuardrail.Latency,
    val cpu: TailMetricGuardrail = TailMetricGuardrail.Cpu,
    val maxExceptionRatio: Double = DEFAULT_MAX_EXCEPTION_RATIO,
    val minExceptionFailures: Long = DEFAULT_MIN_EXCEPTION_FAILURES,
) {
    init {
        require(maxTelemetryAgeMillis > 0L) { "maxTelemetryAgeMillis must be positive" }
        require(maxFutureSkewMillis >= 0L) { "maxFutureSkewMillis must be non-negative" }
        require(maxExceptionRatio > 1.0 && maxExceptionRatio.isFinite()) {
            "maxExceptionRatio must be finite and > 1.0"
        }
        require(minExceptionFailures > 0L) { "minExceptionFailures must be positive" }
    }

    companion object {
        const val DEFAULT_MAX_TELEMETRY_AGE_MILLIS: Long = 180_000L
        const val DEFAULT_MAX_FUTURE_SKEW_MILLIS: Long = 60_000L
        const val DEFAULT_MAX_EXCEPTION_RATIO: Double = 2.0
        const val DEFAULT_MIN_EXCEPTION_FAILURES: Long = 5L
    }
}

internal object ContinuousGuardrailEvaluator {
    fun evaluateTail(
        pair: ContinuousMetricPair,
        guardrail: TailMetricGuardrail,
        trigger: String,
        samples: Pair<Long, Long>,
        alpha: Double,
    ): MetricCheckResult {
        val (baselineSamples, candidateSamples) = samples
        val base = pair.baselineP95Ms
        val cand = pair.candidateP95Ms
        if (!isValidNonNegative(base) || !isValidNonNegative(cand)) {
            return MetricCheckResult(
                metricName = pair.metricName,
                trigger = trigger,
                verdict = MetricCheckVerdict.Elevated,
                baselineValue = base,
                candidateValue = cand,
                delta = 0.0,
                ratio = 1.0,
                reason = "invalid_${pair.metricName}",
            )
        }
        val delta = cand - base
        val ratio = safeRatio(base, cand)
        if (baselineSamples < guardrail.minSamplesPerArm || candidateSamples < guardrail.minSamplesPerArm) {
            return MetricCheckResult(
                metricName = pair.metricName,
                trigger = trigger,
                verdict = MetricCheckVerdict.InsufficientSamples,
                baselineValue = base,
                candidateValue = cand,
                delta = delta,
                ratio = ratio,
                reason = "insufficient_samples_${pair.metricName}",
            )
        }
        return classifyTail(pair, guardrail, trigger, samples, alpha)
    }

    private fun classifyTail(
        pair: ContinuousMetricPair,
        guardrail: TailMetricGuardrail,
        trigger: String,
        samples: Pair<Long, Long>,
        alpha: Double,
    ): MetricCheckResult {
        val base = pair.baselineP95Ms
        val cand = pair.candidateP95Ms
        val delta = cand - base
        val ratio = safeRatio(base, cand)
        val welchLogLr = welchLogLikelihoodRatio(pair, guardrail, samples.first, samples.second)
        val haltThreshold = ln(1.0 / alpha)
        val hardCeilingHit = guardrail.hardCeilingMs != null && cand >= guardrail.hardCeilingMs
        val verdict = tailVerdict(delta, ratio, welchLogLr, haltThreshold, hardCeilingHit, guardrail)
        val effectiveLogLr = if (verdict == MetricCheckVerdict.Halt) maxOf(welchLogLr, haltThreshold) else welchLogLr
        return MetricCheckResult(
            metricName = pair.metricName,
            trigger = trigger,
            verdict = verdict,
            baselineValue = base,
            candidateValue = cand,
            delta = delta,
            ratio = ratio,
            logLikelihoodRatio = effectiveLogLr,
            reason = tailReason(pair.metricName, verdict, hardCeilingHit),
        )
    }

    private fun tailVerdict(
        delta: Double,
        ratio: Double,
        welchLogLr: Double,
        haltThreshold: Double,
        hardCeilingHit: Boolean,
        guardrail: TailMetricGuardrail,
    ): MetricCheckVerdict {
        val tailBreached = delta >= guardrail.minDeltaMs && ratio >= guardrail.maxRatio
        val meanBreached = welchLogLr >= haltThreshold && delta >= guardrail.minDeltaMs
        val elevated = delta >= guardrail.advanceMaxDeltaMs && ratio >= guardrail.advanceMaxRatio
        return when {
            hardCeilingHit || tailBreached || meanBreached -> MetricCheckVerdict.Halt
            elevated -> MetricCheckVerdict.Elevated
            else -> MetricCheckVerdict.Healthy
        }
    }

    fun evaluateExceptions(
        observation: RolloutObservation,
        guardrails: MetricGuardrails,
        alpha: Double,
        tau: Double,
    ): MetricCheckResult? {
        val baseExc = observation.signals.baselineExceptions
        val candExc = observation.signals.candidateExceptions
        if (baseExc == 0L && candExc == 0L) return null
        val nb = observation.baselineSamples.toDouble()
        val nc = observation.candidateSamples.toDouble()
        val pb = (baseExc.toDouble() / nb).coerceAtMost(1.0)
        val pc = (candExc.toDouble() / nc).coerceAtMost(1.0)
        val delta = pc - pb
        val logLr = bernoulliLogLikelihoodRatio(pb, pc, nb, nc, tau)
        val haltThreshold = ln(1.0 / alpha)
        val verdict = exceptionVerdict(pb, pc, candExc, logLr, haltThreshold, guardrails)
        val effectiveLogLr = if (verdict == MetricCheckVerdict.Halt) maxOf(logLr, haltThreshold) else logLr
        val reason = if (verdict == MetricCheckVerdict.Halt) {
            "exception_rate_regression"
        } else {
            "exceptions_within_margin"
        }
        return MetricCheckResult(
            metricName = "${observation.metricName}.exceptions",
            trigger = "exception_rate_regression_halt",
            verdict = verdict,
            baselineValue = pb,
            candidateValue = pc,
            delta = delta,
            ratio = safeRatio(pb, pc),
            logLikelihoodRatio = effectiveLogLr,
            reason = reason,
        )
    }

    private fun exceptionVerdict(
        pb: Double,
        pc: Double,
        candExc: Long,
        logLr: Double,
        haltThreshold: Double,
        guardrails: MetricGuardrails,
    ): MetricCheckVerdict {
        val delta = pc - pb
        val meetsFloor = candExc >= guardrails.minExceptionFailures
        val ratioBreach = pb == 0.0 || pc > pb * guardrails.maxExceptionRatio
        val msprtBreach = delta > 0.0 && logLr >= haltThreshold
        val warningRatio = 1.0 + (guardrails.maxExceptionRatio - 1.0) * 0.5
        return when {
            meetsFloor && (msprtBreach || ratioBreach) -> MetricCheckVerdict.Halt
            delta > 0.0 && pb > 0.0 && pc > pb * warningRatio -> MetricCheckVerdict.Elevated
            else -> MetricCheckVerdict.Healthy
        }
    }

    private fun isValidNonNegative(value: Double): Boolean = value.isFinite() && value >= 0.0

    private fun welchLogLikelihoodRatio(
        pair: ContinuousMetricPair,
        guardrail: TailMetricGuardrail,
        baselineSamples: Long,
        candidateSamples: Long,
    ): Double {
        val baseMean = pair.baselineMeanMs ?: return 0.0
        val candMean = pair.candidateMeanMs ?: return 0.0
        val baseVar = pair.baselineVarianceMs2 ?: return 0.0
        val candVar = pair.candidateVarianceMs2 ?: return 0.0
        if (!baseMean.isFinite() || !candMean.isFinite() || baseVar < 0.0 || candVar < 0.0) return 0.0
        val theta = candMean - baseMean
        if (theta <= 0.0) return 0.0
        val variance = baseVar / baselineSamples.toDouble() + candVar / candidateSamples.toDouble()
        if (variance <= 0.0 || !variance.isFinite()) return 0.0
        val tau = maxOf(baseMean * 0.1, guardrail.minDeltaMs * 0.5, 1.0)
        val tau2 = tau * tau
        val denom = variance + tau2
        return 0.5 * ln(variance / denom) + (tau2 * theta * theta) / (2.0 * variance * denom)
    }

    private fun bernoulliLogLikelihoodRatio(
        pb: Double,
        pc: Double,
        nb: Double,
        nc: Double,
        tau: Double,
    ): Double {
        val theta = pc - pb
        val rawVariance = (pb * (1.0 - pb)) / nb + (pc * (1.0 - pc)) / nc
        val variance = if (rawVariance > 0.0) {
            rawVariance
        } else {
            val pbSmooth = 0.5 / (nb + 1.0)
            val pcSmooth = 0.5 / (nc + 1.0)
            (pbSmooth * (1.0 - pbSmooth)) / nb + (pcSmooth * (1.0 - pcSmooth)) / nc
        }
        val tau2 = tau * tau
        val denom = variance + tau2
        return 0.5 * ln(variance / denom) + (tau2 * theta * theta) / (2.0 * variance * denom)
    }

    private fun safeRatio(baseline: Double, candidate: Double): Double = when {
        baseline > 0.0 -> candidate / baseline
        candidate > 0.0 -> Double.POSITIVE_INFINITY
        else -> 1.0
    }

    private fun tailReason(metricName: String, verdict: MetricCheckVerdict, hardCeilingHit: Boolean): String = when {
        hardCeilingHit -> "${metricName}_hard_ceiling_exceeded"
        verdict == MetricCheckVerdict.Halt -> "${metricName}_regression"
        verdict == MetricCheckVerdict.Elevated -> "${metricName}_elevated"
        verdict == MetricCheckVerdict.InsufficientSamples -> "insufficient_samples_$metricName"
        else -> "${metricName}_within_margin"
    }
}
