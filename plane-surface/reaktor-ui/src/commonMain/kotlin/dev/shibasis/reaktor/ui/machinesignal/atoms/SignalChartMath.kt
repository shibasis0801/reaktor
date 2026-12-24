package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.runtime.Immutable
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

enum class SignalBarLayout { Grouped, Stacked }

@Immutable
data class SignalChartSeries(
    val id: String,
    val label: String,
    val values: List<Double>,
    val ink: InkRole = Ink.Accent,
    val nullableValues: List<Double?>? = null,
) {
    fun resolvedValues(): List<Double?> =
        nullableValues ?: values.map { if (it.isFinite()) it else null }
}

@Immutable
data class SignalBarSegment(
    val label: String,
    val value: Double,
    val ink: InkRole = Ink.Accent,
)

@Immutable
data class SignalBarGroup(
    val label: String,
    val segments: List<SignalBarSegment>,
)

@Immutable
data class SignalHorizontalBarItem(
    val label: String,
    val value: Double,
    val displayValue: String,
    val shareLabel: String = "",
    val ink: InkRole = Ink.Accent,
)

@Immutable
data class SignalDonutSegment(
    val label: String,
    val value: Double,
    val ink: InkRole = Ink.Accent,
)

@Immutable
data class SignalWaterfallSpan(
    val id: String,
    val label: String,
    val startMs: Double,
    val durationMs: Double,
    val detail: String = "",
    val ink: InkRole = Ink.Accent,
)

@Immutable
data class SignalValueRange(
    val min: Double,
    val max: Double,
    val ticks: List<Double>,
) {
    val span: Double get() = (max - min).coerceAtLeast(1e-9)
}

@Immutable
data class SignalNormalizedSpan(
    val id: String,
    val startFraction: Float,
    val widthFraction: Float,
)

fun computeChartRange(
    values: List<Double>,
    includeZero: Boolean = true,
    tickCount: Int = 4,
): SignalValueRange {
    val finite = values.filter { it.isFinite() }
    val count = tickCount.coerceAtLeast(2)
    if (finite.isEmpty()) {
        return SignalValueRange(0.0, 1.0, buildLinearTicks(0.0, 1.0, count))
    }
    var low = finite.min()
    var high = finite.max()
    if (includeZero) {
        low = minOf(low, 0.0)
        high = maxOf(high, 0.0)
    }
    if (abs(high - low) < 1e-9) {
        val pad = if (abs(high) < 1e-9) 1.0 else abs(high) * 0.25
        low = if (includeZero && high >= 0.0) 0.0 else low - pad
        high += pad
    }
    val step = niceStep((high - low) / (count - 1))
    val niceMin = floor(low / step) * step
    val niceMax = kotlin.math.ceil(high / step) * step
    return SignalValueRange(niceMin, niceMax, buildLinearTicks(niceMin, niceMax, count))
}

fun normalizeSeries(values: List<Double>, range: SignalValueRange): List<Float> =
    values.map { raw ->
        val safe = if (raw.isFinite()) raw else range.min
        ((safe - range.min) / range.span).toFloat().coerceIn(0f, 1f)
    }

fun normalizeNullableSeries(values: List<Double?>, range: SignalValueRange): List<Float?> =
    values.map { raw ->
        if (raw == null || !raw.isFinite()) null
        else ((raw - range.min) / range.span).toFloat().coerceIn(0f, 1f)
    }

fun bucketNullableSeries(values: List<Double?>, maxBuckets: Int): List<Double?> {
    if (maxBuckets <= 0 || values.isEmpty()) return emptyList()
    if (values.size <= maxBuckets) return values
    val bucketSize = values.size.toDouble() / maxBuckets
    return List(maxBuckets) { index ->
        val start = floor(index * bucketSize).toInt().coerceIn(0, values.lastIndex)
        val end = floor((index + 1) * bucketSize).toInt().coerceIn(start + 1, values.size)
        var sum = 0.0
        var count = 0
        for (i in start until end) {
            val sample = values[i]
            if (sample != null && sample.isFinite()) {
                sum += sample
                count++
            }
        }
        if (count == 0) null else sum / count
    }
}

fun bucketSeries(values: List<Double>, maxBuckets: Int): List<Double> {
    if (maxBuckets <= 0 || values.isEmpty()) return emptyList()
    if (values.size <= maxBuckets) return values
    val bucketSize = values.size.toDouble() / maxBuckets
    return List(maxBuckets) { index ->
        val start = floor(index * bucketSize).toInt().coerceIn(0, values.lastIndex)
        val end = floor((index + 1) * bucketSize).toInt().coerceIn(start + 1, values.size)
        var sum = 0.0
        var count = 0
        for (i in start until end) {
            val sample = values[i]
            if (sample.isFinite()) {
                sum += sample
                count++
            }
        }
        if (count == 0) 0.0 else sum / count
    }
}

fun nearestBucketIndex(
    pointerX: Float,
    plotLeft: Float,
    plotWidth: Float,
    count: Int,
): Int? {
    if (count <= 0 || plotWidth <= 0f) return null
    val localX = pointerX - plotLeft
    if (localX < 0f || localX > plotWidth) return null
    if (count == 1) return 0
    val ratio = (localX / plotWidth).coerceIn(0f, 1f)
    return (ratio * (count - 1)).roundToInt().coerceIn(0, count - 1)
}

fun barGroupIndexAt(
    pointerX: Float,
    plotLeft: Float,
    plotWidth: Float,
    groupCount: Int,
): Int? {
    if (groupCount <= 0 || plotWidth <= 0f) return null
    val localX = pointerX - plotLeft
    if (localX < 0f || localX > plotWidth) return null
    val slotWidth = plotWidth / groupCount
    return (localX / slotWidth).toInt().coerceIn(0, groupCount - 1)
}

fun computeDonutFractions(segments: List<SignalDonutSegment>): List<Float> {
    if (segments.isEmpty()) return emptyList()
    val sanitized = segments.map { segment ->
        if (segment.value.isFinite() && segment.value > 0.0) segment.value else 0.0
    }
    val total = sanitized.sum()
    if (total <= 0.0) return List(segments.size) { 0f }
    return sanitized.map { value -> (value / total).toFloat().coerceIn(0f, 1f) }
}

/**
 * Largest-remainder (Hamilton) integer rounding so legend percentages always sum to 100%
 * whenever at least one segment has a positive value.
 */
fun computeDonutPercentages(fractions: List<Float>): List<Int> {
    if (fractions.isEmpty()) return emptyList()
    val nonNegative = fractions.map { if (it.isFinite() && it > 0f) it.toDouble() else 0.0 }
    val total = nonNegative.sum()
    if (total <= 0.0) return List(fractions.size) { 0 }
    val scaled = nonNegative.map { (it / total) * 100.0 }
    val floors = scaled.map { floor(it).toInt() }.toMutableList()
    val remainder = 100 - floors.sum()
    if (remainder > 0) {
        val order = scaled.indices.sortedWith(
            compareByDescending<Int> { scaled[it] - floors[it] }
                .thenByDescending { nonNegative[it] }
                .thenBy { it },
        )
        for (i in 0 until remainder.coerceAtMost(order.size)) {
            floors[order[i]] = floors[order[i]] + 1
        }
    }
    return floors
}

fun donutSegmentIndexAt(
    dx: Float,
    dy: Float,
    innerRadius: Float,
    outerRadius: Float,
    fractions: List<Float>,
): Int? {
    val distance = hypot(dx, dy)
    if (distance < innerRadius || distance > outerRadius) return null
    val rawAngle = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI + 90.0 + 360.0) % 360.0
    val targetFraction = (rawAngle / 360.0).toFloat()
    var cursor = 0f
    fractions.forEachIndexed { index, fraction ->
        if (fraction > 0f && targetFraction >= cursor && targetFraction <= cursor + fraction) {
            return index
        }
        cursor += fraction
    }
    return null
}

fun computeWaterfallSpans(
    spans: List<SignalWaterfallSpan>,
    totalDurationMs: Double,
): List<SignalNormalizedSpan> {
    if (spans.isEmpty()) return emptyList()
    val maxEnd = spans.maxOfOrNull { maxOf(0.0, it.startMs) + maxOf(0.0, it.durationMs) } ?: 0.0
    val effectiveTotal = when {
        totalDurationMs.isFinite() && totalDurationMs > 0.0 -> totalDurationMs
        maxEnd > 0.0 -> maxEnd
        else -> 1.0
    }
    return spans.map { span ->
        val safeStart = if (span.startMs.isFinite()) span.startMs.coerceAtLeast(0.0) else 0.0
        val safeDuration = if (span.durationMs.isFinite()) span.durationMs.coerceAtLeast(0.0) else 0.0
        val startFrac = (safeStart / effectiveTotal).toFloat().coerceIn(0f, 1f)
        val rawWidth = (safeDuration / effectiveTotal).toFloat().coerceAtLeast(0f)
        val widthFrac = rawWidth.coerceAtMost(1f - startFrac)
        SignalNormalizedSpan(span.id, startFrac, if (safeDuration > 0.0) maxOf(widthFrac, 0.01f) else 0f)
    }
}

fun formatCompactNumber(value: Double): String {
    if (!value.isFinite()) return "0"
    val absVal = abs(value)
    return when {
        absVal >= 1_000_000_000.0 -> "${formatOneDecimal(value / 1_000_000_000.0)}B"
        absVal >= 1_000_000.0 -> "${formatOneDecimal(value / 1_000_000.0)}M"
        absVal >= 1_000.0 -> "${formatOneDecimal(value / 1_000.0)}K"
        abs(value - value.roundToInt()) < 0.005 -> value.roundToInt().toString()
        else -> formatOneDecimal(value)
    }
}

fun formatDurationMs(ms: Double): String {
    if (!ms.isFinite() || ms < 0.0) return "—"
    if (ms < 1_000.0) return "${ms.roundToInt()}ms"
    val seconds = ms / 1_000.0
    if (seconds < 60.0) {
        val tenths = (seconds * 10.0).roundToInt()
        if (tenths >= 600) return "1m 00s"
        val whole = tenths / 10
        val frac = tenths % 10
        return if (frac == 0) "${whole}s" else "$whole.${frac}s"
    }
    val totalSeconds = seconds.roundToInt()
    val hours = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    val secStr = if (secs < 10) "0$secs" else "$secs"
    return if (hours > 0) {
        val minStr = if (mins < 10) "0$mins" else "$mins"
        "${hours}h ${minStr}m ${secStr}s"
    } else {
        "${mins}m ${secStr}s"
    }
}

private fun formatOneDecimal(value: Double): String {
    val tenths = (value * 10.0).roundToInt()
    val sign = if (tenths < 0) "-" else ""
    val whole = abs(tenths) / 10
    val frac = abs(tenths) % 10
    return if (frac == 0) "$sign$whole" else "$sign$whole.$frac"
}

private fun niceStep(rawStep: Double): Double {
    val safe = rawStep.coerceAtLeast(1e-9)
    val exponent = floor(log10(safe))
    val base = 10.0.pow(exponent)
    val fraction = safe / base
    val rounded = when {
        fraction <= 1.0 -> 1.0
        fraction <= 2.0 -> 2.0
        fraction <= 5.0 -> 5.0
        else -> 10.0
    }
    return rounded * base
}

private fun buildLinearTicks(min: Double, max: Double, count: Int): List<Double> {
    val step = (max - min) / (count - 1)
    return List(count) { index -> min + step * index }
}
