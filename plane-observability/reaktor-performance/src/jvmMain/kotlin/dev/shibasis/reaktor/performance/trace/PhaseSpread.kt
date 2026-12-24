package dev.shibasis.reaktor.performance.trace

import dev.shibasis.reaktor.performance.ReaktorPerformanceCollector
import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

@Serializable
data class Quantiles(
    val min: Double,
    val median: Double,
    val p95: Double,
    val max: Double,
)

/**
 * One measure over the traces of one scenario. [absent] counts the traces where the phase never
 * happened; they stay out of the quantiles instead of being read as zero, and [millis] is null when
 * no trace had it. [evidence] is Inferred as soon as one contributing time was.
 */
@Serializable
data class PhaseSpread(
    val name: String,
    val samples: Int,
    val absent: Int,
    val evidence: PhaseEvidence,
    val millis: Quantiles?,
)

/** When each phase started, counted from its request's origin. */
fun List<TraceSnapshot>.phaseOffsets(): List<PhaseSpread> = spreads { it.offsetNanos }

/** How long each timed phase took. Instants have no duration and report no quantiles. */
fun List<TraceSnapshot>.phaseDurations(): List<PhaseSpread> = spreads { it.durationNanos }

/**
 * The time from the start of [from] to the start of [to] in each trace, as one measure called [name].
 * A trace that lacks either phase is absent from it.
 */
fun List<TraceSnapshot>.phaseGap(name: String, from: String, to: String): PhaseSpread {
    val ends = mapNotNull { trace -> trace.mark(from)?.let { start -> trace.mark(to)?.let { end -> start to end } } }
    val values = ends.map { (start, end) -> (end.offsetNanos - start.offsetNanos) / NANOS_PER_MILLI }.sorted()
    return PhaseSpread(
        name = name,
        samples = values.size,
        absent = size - ends.size,
        evidence = ends.flatMap { it.toList() }.maxOfOrNull(PhaseMark::evidence) ?: PhaseEvidence.Sampled,
        millis = values.takeIf { it.isNotEmpty() }?.let(::quantiles),
    )
}

/** Adds each spread to a report as a sample, with the 95th percentile and absences as metrics. */
fun ReaktorPerformanceCollector.record(scenario: String, spreads: List<PhaseSpread>) {
    spreads.forEach { spread ->
        val name = "$scenario.${spread.name}"
        metric("$name.absent", spread.absent.toDouble(), "traces")
        val millis = spread.millis ?: return@forEach
        sample(name, spread.samples, medianMs = millis.median, bestMs = millis.min, worstMs = millis.max)
        metric("$name.p95", millis.p95, "ms")
    }
}

private fun List<TraceSnapshot>.spreads(measure: (PhaseMark) -> Long?): List<PhaseSpread> {
    val names = flatMap { trace -> trace.marks.map(PhaseMark::name) + trace.missing }.distinct()
    return names.map { name ->
        val marks = mapNotNull { it.mark(name) }
        val values = marks.mapNotNull(measure).map { it / NANOS_PER_MILLI }.sorted()
        PhaseSpread(
            name = name,
            samples = values.size,
            absent = size - marks.size,
            evidence = marks.map(PhaseMark::evidence).maxByOrNull { it.ordinal } ?: PhaseEvidence.Sampled,
            millis = values.takeIf { it.isNotEmpty() }?.let(::quantiles),
        )
    }
}

private fun quantiles(sorted: List<Double>): Quantiles =
    Quantiles(sorted.first(), percentile(sorted, 0.5), percentile(sorted, 0.95), sorted.last())

private fun percentile(sorted: List<Double>, fraction: Double): Double =
    sorted[((sorted.size - 1) * fraction).roundToLong().toInt().coerceIn(0, sorted.lastIndex)]

private const val NANOS_PER_MILLI = 1_000_000.0
