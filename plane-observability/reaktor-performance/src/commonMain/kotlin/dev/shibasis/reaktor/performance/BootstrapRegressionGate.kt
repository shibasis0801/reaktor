package dev.shibasis.reaktor.performance

import kotlin.math.floor
import kotlinx.serialization.Serializable

@Serializable
enum class SampleArm {
    Baseline,
    Candidate,
}

@Serializable
data class InterleavedSample(
    val arm: SampleArm,
    val value: Double,
)

@Serializable
data class BenchmarkMetricSeries(
    val metric: String,
    val samples: List<InterleavedSample>,
    val direction: ReaktorPerformanceBudgetDirection = ReaktorPerformanceBudgetDirection.Max,
) {
    companion object {
        fun fromInterleavedPairs(
            metric: String,
            pairs: List<Pair<Double, Double>>,
            direction: ReaktorPerformanceBudgetDirection = ReaktorPerformanceBudgetDirection.Max,
        ): BenchmarkMetricSeries =
            BenchmarkMetricSeries(
                metric = metric,
                samples = pairs.flatMap { (baseline, candidate) ->
                    listOf(
                        InterleavedSample(SampleArm.Baseline, baseline),
                        InterleavedSample(SampleArm.Candidate, candidate),
                    )
                },
                direction = direction,
            )
    }
}

@Serializable
data class BootstrapGateConfig(
    val requiredMetrics: Set<String> = emptySet(),
    val tolerance: Double = DEFAULT_TOLERANCE,
    val minSamplesPerArm: Int = DEFAULT_MIN_SAMPLES_PER_ARM,
    val bootstrapIterations: Int = DEFAULT_BOOTSTRAP_ITERATIONS,
    val confidenceLevel: Double = DEFAULT_CONFIDENCE_LEVEL,
    val seed: Long = DEFAULT_SEED,
) {
    init {
        require(tolerance >= 0.0 && tolerance.isFinite()) { "tolerance must be finite and non-negative" }
        require(minSamplesPerArm >= DEFAULT_MIN_SAMPLES_PER_ARM) {
            "minSamplesPerArm must be at least $DEFAULT_MIN_SAMPLES_PER_ARM"
        }
        require(bootstrapIterations >= 200) { "bootstrapIterations must be at least 200" }
        require(confidenceLevel > 0.0 && confidenceLevel < 1.0) { "confidenceLevel must be in (0, 1)" }
    }

    companion object {
        const val DEFAULT_TOLERANCE: Double = 0.05
        const val DEFAULT_MIN_SAMPLES_PER_ARM: Int = 10
        const val DEFAULT_BOOTSTRAP_ITERATIONS: Int = 2_000
        const val DEFAULT_CONFIDENCE_LEVEL: Double = 0.95
        const val DEFAULT_SEED: Long = 0x5EED_CAFE_1234_5678L
    }
}

@Serializable
sealed interface MetricGateVerdict {
    val metric: String
    val passed: Boolean

    @Serializable
    data class Passed(
        override val metric: String,
        val observedMedianRatio: Double,
        val lowerBound95: Double,
        val upperBound95: Double,
        val baselineMedian: Double,
        val candidateMedian: Double,
        val baselineCount: Int,
        val candidateCount: Int,
    ) : MetricGateVerdict {
        override val passed: Boolean get() = true
    }

    @Serializable
    data class Regressed(
        override val metric: String,
        val observedMedianRatio: Double,
        val lowerBound95: Double,
        val upperBound95: Double,
        val threshold: Double,
        val baselineMedian: Double,
        val candidateMedian: Double,
        val baselineCount: Int,
        val candidateCount: Int,
    ) : MetricGateVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class InsufficientSamples(
        override val metric: String,
        val baselineCount: Int,
        val candidateCount: Int,
        val requiredPerArm: Int,
    ) : MetricGateVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class NotInterleaved(
        override val metric: String,
        val armTransitions: Int,
        val requiredTransitions: Int,
    ) : MetricGateVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class InvalidValues(
        override val metric: String,
        val reason: String,
    ) : MetricGateVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class MissingRequiredMetric(
        override val metric: String,
    ) : MetricGateVerdict {
        override val passed: Boolean get() = false
    }
}

@Serializable
data class BootstrapGateDecision(
    val passed: Boolean,
    val verdicts: List<MetricGateVerdict>,
    val confidenceLevel: Double = BootstrapGateConfig.DEFAULT_CONFIDENCE_LEVEL,
    val tolerance: Double = BootstrapGateConfig.DEFAULT_TOLERANCE,
) {
    val failures: List<MetricGateVerdict> get() = verdicts.filterNot(MetricGateVerdict::passed)
}

/**
 * Bootstrap Performance Regression Gate.
 *
 * Requires at least 10 interleaved baseline/candidate samples per metric, fails when the
 * bootstrap 95% median-ratio lower bound exceeds `1 + tolerance` (default 5%), and fails
 * closed on missing required metrics or empty input.
 */
class BootstrapRegressionGate(
    private val config: BootstrapGateConfig = BootstrapGateConfig(),
) {
    fun evaluate(series: List<BenchmarkMetricSeries>): BootstrapGateDecision {
        val grouped = series.groupBy(BenchmarkMetricSeries::metric)
        val verdicts = mutableListOf<MetricGateVerdict>()
        val seen = hashSetOf<String>()

        for (required in config.requiredMetrics.sorted()) {
            seen += required
            val found = grouped[required]
            verdicts += when {
                found == null -> MetricGateVerdict.MissingRequiredMetric(required)
                found.size > 1 -> MetricGateVerdict.InvalidValues(required, "duplicate metric series")
                else -> evaluateMetric(found.single())
            }
        }
        for (entry in series) {
            if (seen.add(entry.metric)) {
                val found = grouped.getValue(entry.metric)
                verdicts += if (found.size > 1) {
                    MetricGateVerdict.InvalidValues(entry.metric, "duplicate metric series")
                } else {
                    evaluateMetric(entry)
                }
            }
        }
        val passed = verdicts.isNotEmpty() && verdicts.all(MetricGateVerdict::passed)
        return BootstrapGateDecision(
            passed = passed,
            verdicts = verdicts,
            confidenceLevel = config.confidenceLevel,
            tolerance = config.tolerance,
        )
    }

    fun evaluateMetric(series: BenchmarkMetricSeries): MetricGateVerdict {
        if (series.metric.isBlank()) {
            return MetricGateVerdict.InvalidValues(series.metric, "metric name must not be blank")
        }
        val baseline = mutableListOf<Double>()
        val candidate = mutableListOf<Double>()
        for (sample in series.samples) {
            if (!sample.value.isFinite() || sample.value <= 0.0) {
                return MetricGateVerdict.InvalidValues(series.metric, "all samples must be finite and > 0")
            }
            if (sample.arm == SampleArm.Baseline) baseline += sample.value else candidate += sample.value
        }
        if (baseline.size < config.minSamplesPerArm || candidate.size < config.minSamplesPerArm) {
            return MetricGateVerdict.InsufficientSamples(
                metric = series.metric,
                baselineCount = baseline.size,
                candidateCount = candidate.size,
                requiredPerArm = config.minSamplesPerArm,
            )
        }
        val transitions = countArmTransitions(series.samples)
        val minTransitions = minOf(baseline.size, candidate.size)
        if (transitions < minTransitions) {
            return MetricGateVerdict.NotInterleaved(series.metric, transitions, minTransitions)
        }
        return evaluateBootstrapRatios(
            series.metric,
            baseline.toDoubleArray(),
            candidate.toDoubleArray(),
            series.direction,
        )
    }

    private fun evaluateBootstrapRatios(
        metric: String,
        baseline: DoubleArray,
        candidate: DoubleArray,
        direction: ReaktorPerformanceBudgetDirection,
    ): MetricGateVerdict {
        val baselineMedian = median(baseline)
        val candidateMedian = median(candidate)
        val observedRatio = candidateMedian / baselineMedian
        val rng = SplitMix64(config.seed xor metric.hashCode().toLong())
        val ratios = DoubleArray(config.bootstrapIterations)
        val baseSample = DoubleArray(baseline.size)
        val candSample = DoubleArray(candidate.size)
        for (iteration in 0 until config.bootstrapIterations) {
            resample(baseline, baseSample, rng)
            resample(candidate, candSample, rng)
            ratios[iteration] = median(candSample) / median(baseSample)
        }
        ratios.sort()
        val alphaTail = (1.0 - config.confidenceLevel) / 2.0
        val lowerBound = percentile(ratios, alphaTail)
        val upperBound = percentile(ratios, 1.0 - alphaTail)
        val threshold = when (direction) {
            ReaktorPerformanceBudgetDirection.Max -> 1.0 + config.tolerance
            ReaktorPerformanceBudgetDirection.Min -> (1.0 - config.tolerance).coerceAtLeast(0.0)
        }
        val regressed = when (direction) {
            ReaktorPerformanceBudgetDirection.Max -> lowerBound > threshold
            ReaktorPerformanceBudgetDirection.Min -> upperBound < threshold
        }
        return if (regressed) {
            MetricGateVerdict.Regressed(
                metric = metric,
                observedMedianRatio = observedRatio,
                lowerBound95 = lowerBound,
                upperBound95 = upperBound,
                threshold = threshold,
                baselineMedian = baselineMedian,
                candidateMedian = candidateMedian,
                baselineCount = baseline.size,
                candidateCount = candidate.size,
            )
        } else {
            MetricGateVerdict.Passed(
                metric = metric,
                observedMedianRatio = observedRatio,
                lowerBound95 = lowerBound,
                upperBound95 = upperBound,
                baselineMedian = baselineMedian,
                candidateMedian = candidateMedian,
                baselineCount = baseline.size,
                candidateCount = candidate.size,
            )
        }
    }

    private fun countArmTransitions(samples: List<InterleavedSample>): Int {
        var transitions = 0
        for (index in 1 until samples.size) {
            if (samples[index].arm != samples[index - 1].arm) transitions++
        }
        return transitions
    }

    private fun resample(source: DoubleArray, target: DoubleArray, rng: SplitMix64) {
        val size = source.size
        for (index in 0 until size) {
            target[index] = source[rng.nextInt(size)]
        }
    }

    private fun median(values: DoubleArray): Double {
        val copy = values.copyOf()
        copy.sort()
        val middle = copy.size / 2
        return if (copy.size % 2 == 1) copy[middle] else (copy[middle - 1] + copy[middle]) / 2.0
    }

    private fun percentile(sorted: DoubleArray, probability: Double): Double {
        val clamped = probability.coerceIn(0.0, 1.0)
        val rawIndex = floor(clamped * (sorted.size - 1)).toInt()
        return sorted[rawIndex.coerceIn(0, sorted.lastIndex)]
    }

    private class SplitMix64(private var state: Long) {
        fun nextLong(): Long {
            state += -7046029254386353131L
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            return z xor (z ushr 31)
        }

        fun nextInt(bound: Int): Int = ((nextLong() ushr 1) % bound.toLong()).toInt()
    }
}
