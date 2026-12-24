package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

data class EdgeLabelCandidate(
    val linkIndex: Int,
    val label: String,
    val memberCount: Int,
    val priority: Int,
    val anchorX: Float,
    val anchorY: Float,
    val colorArgb: Int,
    val verticalCorridor: Boolean = false,
)

data class BundledEdgeLabel(
    val primaryLinkIndex: Int,
    val text: String,
    val totalCount: Int,
    val priority: Int,
    val colorArgb: Int,
)

data class BlueprintContrastProfile(
    val isLight: Boolean,
    val grid: CanvasGrid,
    val restingLinkAlpha: Float,
    val focusedMutedLinkAlpha: Float,
    val frameFillAlpha: Float,
    val frameMutedFillAlpha: Float,
    val frameOutlineColor: Color,
    val frameOutlineAlpha: Float,
    val overviewCardTint: Float,
    val cardBorderColor: Color,
    val pillSurfaceColor: Color,
    val pillBorderColor: Color,
    val shadowColor: Color,
) {
    /** The theme's ink, dark or light, that reads better on [fill]. */
    fun contrastInk(fill: Color, colors: MachineSignalColors): Color =
        listOf(colors.textStrong, if (isLight) colors.card else colors.canvas).maxBy { contrastRatio(it, fill) }

    /** A label on a wire, in that wire's own colour and readable on its pill whatever shines through that. */
    fun pillInk(wire: Color): Color = listOf(Color.Black, Color.White).fold(wire.copy(alpha = 1f)) { ink, behind ->
        ink.readableOn(pillSurfaceColor.compositeOver(behind))
    }

    /** The fill of a chip named after a wire: the wire's colour, clear enough of the ink on it. */
    fun chipFill(wire: Color, colors: MachineSignalColors): Color {
        val solid = wire.copy(alpha = 1f)
        return solid.readableOn(contrastInk(solid, colors))
    }

    companion object {
        fun from(colors: MachineSignalColors): BlueprintContrastProfile {
            val light = colors.canvas.luminance() > 0.5f
            return BlueprintContrastProfile(
                isLight = light,
                grid = if (light) {
                    CanvasGrid(
                        minor = colors.lineStrong.copy(alpha = 0.09f),
                        major = colors.lineStrong.copy(alpha = 0.16f),
                    )
                } else {
                    CanvasGrid(
                        minor = colors.textMuted.copy(alpha = 0.04f),
                        major = colors.textMuted.copy(alpha = 0.085f),
                    )
                },
                restingLinkAlpha = if (light) 0.42f else 0.28f,
                focusedMutedLinkAlpha = if (light) 0.34f else 0.28f,
                frameFillAlpha = if (light) 0.62f else 0.50f,
                frameMutedFillAlpha = if (light) 0.32f else 0.22f,
                frameOutlineColor = if (light) colors.lineStrong else colors.line,
                frameOutlineAlpha = if (light) 0.52f else 0.34f,
                overviewCardTint = 0.36f,
                cardBorderColor = if (light) colors.lineStrong.copy(alpha = 0.72f) else colors.line.copy(alpha = 0.58f),
                pillSurfaceColor = colors.card.copy(alpha = 0.96f),
                pillBorderColor = (if (light) colors.lineStrong else colors.line).copy(alpha = if (light) 0.80f else 0.85f),
                shadowColor = (if (light) colors.textStrong else colors.canvas).copy(alpha = if (light) 0.16f else 0.35f),
            )
        }
    }
}

private val EdgeLabelMultiplierPattern = Regex("""^(.*?)\s*[×x]\s*(\d+)$""")
private val EdgeLabelTokenSplit = Regex("""\s*[,·/]\s*""")

object EdgeLabelBundler {
    data class ParsedLabel(val base: String, val count: Int)

    fun parse(raw: String, memberCount: Int = 1): ParsedLabel {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ParsedLabel("", memberCount.coerceAtLeast(1))
        val match = EdgeLabelMultiplierPattern.matchEntire(trimmed)
        if (match != null) {
            val base = match.groupValues[1].trim()
            val explicit = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            return ParsedLabel(base, maxOf(explicit, memberCount.coerceAtLeast(1)))
        }
        val tokens = trimmed.split(EdgeLabelTokenSplit).map(String::trim).filter(String::isNotEmpty)
        if (tokens.size > 1 && tokens.all { it.equals(tokens.first(), ignoreCase = true) }) {
            return ParsedLabel(tokens.first(), maxOf(tokens.size, memberCount.coerceAtLeast(1)))
        }
        return ParsedLabel(trimmed, memberCount.coerceAtLeast(1))
    }

    fun format(base: String, count: Int): String? {
        val clean = base.trim()
        val safeCount = count.coerceAtLeast(1)
        if (clean.isEmpty()) return if (safeCount > 1) "×$safeCount" else null
        return if (safeCount > 1) "$clean ×$safeCount" else clean
    }

    fun formatBusLabel(rawLabels: List<String>, memberCount: Int = 1): String? {
        val cleaned = rawLabels.map(String::trim).filter { it.isNotEmpty() && it != "×1" }
        val safeMembers = maxOf(memberCount, cleaned.size).coerceAtLeast(1)
        if (cleaned.isEmpty()) return if (safeMembers > 1) "×$safeMembers" else null
        val parsed = cleaned.map { parse(it, 1) }
        val named = parsed.filter { it.base.isNotEmpty() }
        if (named.isEmpty()) return format("", maxOf(safeMembers, parsed.sumOf(ParsedLabel::count)))
        val grouped = linkedMapOf<String, MutableList<ParsedLabel>>()
        named.forEach { entry -> grouped.getOrPut(entry.base.lowercase()) { mutableListOf() } += entry }
        val dominant = grouped.values.maxByOrNull { bucket -> bucket.sumOf(ParsedLabel::count) } ?: return null
        val dominantBase = dominant.first().base
        val total = maxOf(safeMembers, parsed.sumOf(ParsedLabel::count))
        return if (grouped.size == 1) {
            format(dominantBase, total)
        } else {
            val others = grouped.size - 1
            if (total > 1) "$dominantBase +$others ×$total" else "$dominantBase +$others"
        }
    }

    fun bundle(
        candidates: List<EdgeLabelCandidate>,
        corridorRadiusPx: Float = 150f,
    ): List<BundledEdgeLabel> {
        if (candidates.isEmpty()) return emptyList()
        val index = BundleClusterIndex(corridorRadiusPx)
        for (candidate in candidates) {
            val parsed = parse(candidate.label, candidate.memberCount)
            if (parsed.base.isEmpty() && parsed.count <= 1) continue
            index.add(candidate, parsed)
        }
        return index.clusters.mapNotNull(::toBundledLabel)
    }

    private class BundleClusterIndex(private val radius: Float) {
        private val cellSpan = max(1f, radius * 1.6f)
        val clusters = ArrayList<MutableList<Pair<EdgeLabelCandidate, ParsedLabel>>>()
        private val buckets = HashMap<LabelBucketKey, MutableList<Int>>()

        fun add(candidate: EdgeLabelCandidate, parsed: ParsedLabel) {
            val normBase = parsed.base.lowercase()
            val cx = floor(candidate.anchorX / cellSpan).toInt()
            val cy = floor(candidate.anchorY / cellSpan).toInt()
            val matchIndex = findEarliestMatch(candidate, parsed, normBase, cx, cy)
            if (matchIndex >= 0) {
                clusters[matchIndex] += candidate to parsed
                return
            }
            val nextIndex = clusters.size
            clusters += mutableListOf(candidate to parsed)
            if (normBase.isNotEmpty()) {
                buckets.getOrPut(LabelBucketKey(candidate.priority, normBase, cx, cy)) { ArrayList() } += nextIndex
            }
        }

        private fun findEarliestMatch(
            candidate: EdgeLabelCandidate,
            parsed: ParsedLabel,
            normBase: String,
            cx: Int,
            cy: Int,
        ): Int {
            if (normBase.isEmpty()) return -1
            var earliest = Int.MAX_VALUE
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val bucket = buckets[LabelBucketKey(candidate.priority, normBase, cx + dx, cy + dy)] ?: continue
                    earliest = scanBucket(bucket, earliest, candidate, parsed)
                }
            }
            return if (earliest == Int.MAX_VALUE) -1 else earliest
        }

        private fun scanBucket(
            bucket: List<Int>,
            currentEarliest: Int,
            candidate: EdgeLabelCandidate,
            parsed: ParsedLabel,
        ): Int {
            var earliest = currentEarliest
            for (clusterIndex in bucket) {
                if (clusterIndex >= earliest) continue
                val anchor = clusters[clusterIndex].first()
                if (canMerge(anchor.first, anchor.second, candidate, parsed, radius)) earliest = clusterIndex
            }
            return earliest
        }
    }

    private data class LabelBucketKey(
        val priority: Int,
        val base: String,
        val cx: Int,
        val cy: Int,
    )

    private fun canMerge(
        first: EdgeLabelCandidate,
        firstParsed: ParsedLabel,
        second: EdgeLabelCandidate,
        secondParsed: ParsedLabel,
        radius: Float,
    ): Boolean {
        if (first.priority != second.priority) return false
        if (firstParsed.base.isEmpty() || !firstParsed.base.equals(secondParsed.base, ignoreCase = true)) return false
        val dx = abs(first.anchorX - second.anchorX)
        val dy = abs(first.anchorY - second.anchorY)
        val sameVerticalBus = (first.verticalCorridor || second.verticalCorridor) &&
            dx <= radius && dy <= radius * 1.6f
        return sameVerticalBus || hypot(dx, dy) <= radius
    }

    private fun toBundledLabel(
        cluster: List<Pair<EdgeLabelCandidate, ParsedLabel>>,
    ): BundledEdgeLabel? {
        val sorted = cluster.sortedWith(compareBy<Pair<EdgeLabelCandidate, ParsedLabel>> { it.first.anchorX }.thenBy { it.first.anchorY })
        val median = sorted[sorted.size / 2]
        val totalCount = cluster.sumOf { it.second.count }
        val text = format(median.second.base, totalCount) ?: return null
        return BundledEdgeLabel(
            primaryLinkIndex = median.first.linkIndex,
            text = text,
            totalCount = totalCount,
            priority = median.first.priority,
            colorArgb = median.first.colorArgb,
        )
    }
}
