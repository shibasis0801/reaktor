package dev.shibasis.reaktor.performance

import kotlin.math.ln
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

@Serializable
data class EvalTrialSeries(
    val suite: String,
    val successes: Int,
    val trials: Int,
) {
    companion object {
        fun fromOutcomes(suite: String, outcomes: List<Boolean>): EvalTrialSeries =
            EvalTrialSeries(
                suite = suite,
                successes = outcomes.count { it },
                trials = outcomes.size,
            )
    }
}

@Serializable
data class WilsonQualificationConfig(
    val requiredSuites: Set<String> = emptySet(),
    val minPassRate: Double = DEFAULT_MIN_PASS_RATE,
    val confidenceLevel: Double = DEFAULT_CONFIDENCE_LEVEL,
    val minTrials: Int = DEFAULT_MIN_TRIALS,
) {
    init {
        require(minPassRate.isFinite() && minPassRate > 0.0 && minPassRate <= 1.0) {
            "minPassRate must be in (0, 1]"
        }
        require(confidenceLevel.isFinite() && confidenceLevel > 0.0 && confidenceLevel < 1.0) {
            "confidenceLevel must be in (0, 1)"
        }
        require(minTrials >= 1) { "minTrials must be at least 1" }
    }

    companion object {
        const val DEFAULT_MIN_PASS_RATE: Double = 0.80
        const val DEFAULT_CONFIDENCE_LEVEL: Double = 0.95
        const val DEFAULT_MIN_TRIALS: Int = 10
    }
}

@Serializable
sealed interface WilsonSuiteVerdict {
    val suite: String
    val passed: Boolean

    @Serializable
    data class Qualified(
        override val suite: String,
        val successes: Int,
        val trials: Int,
        val observedPassRate: Double,
        val lowerBound: Double,
        val upperBound: Double,
        val zScore: Double,
        val threshold: Double,
    ) : WilsonSuiteVerdict {
        override val passed: Boolean get() = true
    }

    @Serializable
    data class BelowThreshold(
        override val suite: String,
        val successes: Int,
        val trials: Int,
        val observedPassRate: Double,
        val lowerBound: Double,
        val upperBound: Double,
        val zScore: Double,
        val threshold: Double,
    ) : WilsonSuiteVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class InsufficientTrials(
        override val suite: String,
        val successes: Int,
        val trials: Int,
        val minTrials: Int,
    ) : WilsonSuiteVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class MissingRequiredSuite(
        override val suite: String,
    ) : WilsonSuiteVerdict {
        override val passed: Boolean get() = false
    }

    @Serializable
    data class InvalidCounts(
        override val suite: String,
        val reason: String,
    ) : WilsonSuiteVerdict {
        override val passed: Boolean get() = false
    }
}

@Serializable
data class WilsonQualificationDecision(
    val passed: Boolean,
    val confidenceLevel: Double,
    val minPassRate: Double,
    val verdicts: List<WilsonSuiteVerdict>,
) {
    val failures: List<WilsonSuiteVerdict> get() = verdicts.filterNot(WilsonSuiteVerdict::passed)
}

/**
 * Wilson score binomial confidence-interval gate for AI evaluation qualification.
 *
 * Requires each suite to satisfy [WilsonQualificationConfig.minTrials] and have its
 * Wilson score lower confidence bound meet or exceed [WilsonQualificationConfig.minPassRate].
 * Fails closed on empty input, missing required suites, duplicate suites, or invalid counts.
 */
class WilsonQualificationGate(
    private val config: WilsonQualificationConfig = WilsonQualificationConfig(),
) {
    fun evaluate(series: List<EvalTrialSeries>): WilsonQualificationDecision {
        val grouped = series.groupBy(EvalTrialSeries::suite)
        val verdicts = mutableListOf<WilsonSuiteVerdict>()
        val seen = hashSetOf<String>()

        for (required in config.requiredSuites.sorted()) {
            seen += required
            val entries = grouped[required]
            verdicts += when {
                entries == null -> WilsonSuiteVerdict.MissingRequiredSuite(required)
                entries.size > 1 -> WilsonSuiteVerdict.InvalidCounts(required, "duplicate evaluation suite")
                else -> evaluateSuite(entries.single())
            }
        }
        for (entry in series) {
            if (seen.add(entry.suite)) {
                val entries = grouped.getValue(entry.suite)
                verdicts += if (entries.size > 1) {
                    WilsonSuiteVerdict.InvalidCounts(entry.suite, "duplicate evaluation suite")
                } else {
                    evaluateSuite(entry)
                }
            }
        }
        val passed = verdicts.isNotEmpty() && verdicts.all(WilsonSuiteVerdict::passed)
        return WilsonQualificationDecision(
            passed = passed,
            confidenceLevel = config.confidenceLevel,
            minPassRate = config.minPassRate,
            verdicts = verdicts,
        )
    }

    fun evaluateSuite(series: EvalTrialSeries): WilsonSuiteVerdict {
        if (series.suite.isBlank()) {
            return WilsonSuiteVerdict.InvalidCounts(series.suite, "suite name must not be blank")
        }
        if (series.trials <= 0 || series.successes < 0 || series.successes > series.trials) {
            return WilsonSuiteVerdict.InvalidCounts(
                series.suite,
                "successes (${series.successes}) must be in 0..trials (${series.trials}) with trials > 0",
            )
        }
        if (series.trials < config.minTrials) {
            return WilsonSuiteVerdict.InsufficientTrials(
                suite = series.suite,
                successes = series.successes,
                trials = series.trials,
                minTrials = config.minTrials,
            )
        }
        val interval = wilsonInterval(series.successes, series.trials, config.confidenceLevel)
        return if (interval.lower >= config.minPassRate) {
            WilsonSuiteVerdict.Qualified(
                suite = series.suite,
                successes = series.successes,
                trials = series.trials,
                observedPassRate = interval.observed,
                lowerBound = interval.lower,
                upperBound = interval.upper,
                zScore = interval.zScore,
                threshold = config.minPassRate,
            )
        } else {
            WilsonSuiteVerdict.BelowThreshold(
                suite = series.suite,
                successes = series.successes,
                trials = series.trials,
                observedPassRate = interval.observed,
                lowerBound = interval.lower,
                upperBound = interval.upper,
                zScore = interval.zScore,
                threshold = config.minPassRate,
            )
        }
    }

    companion object {
        fun wilsonInterval(
            successes: Int,
            trials: Int,
            confidenceLevel: Double = WilsonQualificationConfig.DEFAULT_CONFIDENCE_LEVEL,
        ): WilsonInterval {
            require(trials > 0) { "trials must be positive" }
            require(successes in 0..trials) { "successes must be in 0..trials" }
            require(confidenceLevel.isFinite() && confidenceLevel > 0.0 && confidenceLevel < 1.0) {
                "confidenceLevel must be in (0, 1)"
            }
            val n = trials.toDouble()
            val pHat = successes.toDouble() / n
            val z = standardNormalQuantile(1.0 - (1.0 - confidenceLevel) / 2.0)
            val z2 = z * z
            val denominator = 1.0 + z2 / n
            val center = (pHat + z2 / (2.0 * n)) / denominator
            val margin = (z / denominator) * sqrt((pHat * (1.0 - pHat) / n) + (z2 / (4.0 * n * n)))
            return WilsonInterval(
                observed = pHat,
                lower = (center - margin).coerceIn(0.0, 1.0),
                upper = (center + margin).coerceIn(0.0, 1.0),
                zScore = z,
            )
        }

        internal fun standardNormalQuantile(probability: Double): Double {
            require(probability.isFinite() && probability > 0.0 && probability < 1.0) {
                "probability must be in (0, 1)"
            }
            return when {
                probability < P_LOW -> {
                    val q = sqrt(-2.0 * ln(probability))
                    rationalLowerTail(q)
                }
                probability <= P_HIGH -> {
                    val q = probability - 0.5
                    rationalCentral(q)
                }
                else -> {
                    val q = sqrt(-2.0 * ln(1.0 - probability))
                    -rationalLowerTail(q)
                }
            }
        }

        private fun rationalCentral(q: Double): Double {
            val r = q * q
            val numerator = (((((A1 * r + A2) * r + A3) * r + A4) * r + A5) * r + A6) * q
            val denominator = ((((B1 * r + B2) * r + B3) * r + B4) * r + B5) * r + 1.0
            return numerator / denominator
        }

        private fun rationalLowerTail(q: Double): Double {
            val numerator = ((((C1 * q + C2) * q + C3) * q + C4) * q + C5) * q + C6
            val denominator = (((D1 * q + D2) * q + D3) * q + D4) * q + 1.0
            return numerator / denominator
        }

        private const val P_LOW = 0.02425
        private const val P_HIGH = 1.0 - P_LOW

        private const val A1 = -3.969683028665376e+01
        private const val A2 = 2.209460984245205e+02
        private const val A3 = -2.759285104469687e+02
        private const val A4 = 1.383577518672690e+02
        private const val A5 = -3.066479806614716e+01
        private const val A6 = 2.506628277459239e+00

        private const val B1 = -5.447609879822406e+01
        private const val B2 = 1.615858368580409e+02
        private const val B3 = -1.556989798598866e+02
        private const val B4 = 6.680131188771972e+01
        private const val B5 = -1.328068155288572e+01

        private const val C1 = -7.784894002430293e-03
        private const val C2 = -3.223964580411365e-01
        private const val C3 = -2.400758277161838e+00
        private const val C4 = -2.549732539343734e+00
        private const val C5 = 4.374664141464968e+00
        private const val C6 = 2.938163982698783e+00

        private const val D1 = 7.784695709041462e-03
        private const val D2 = 3.224671290700398e-01
        private const val D3 = 2.445134137142996e+00
        private const val D4 = 3.754408661907416e+00
    }
}

@Serializable
data class WilsonInterval(
    val observed: Double,
    val lower: Double,
    val upper: Double,
    val zScore: Double,
)
