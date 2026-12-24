package dev.shibasis.reaktor.blueprint.canvas.markers

import androidx.compose.ui.unit.IntSize
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.blueprint.canvas.BlueprintDetailZoom
import dev.shibasis.reaktor.blueprint.canvas.BlueprintMapTitleZoom
import dev.shibasis.reaktor.blueprint.canvas.MaxVisibleMarkers
import kotlin.math.abs

/** The painter and the semantic layer share a transition, including jumps across both boundaries. */
internal class ZoomBand {
    private var previous = 0

    fun level(zoom: Double, map: Boolean, dense: Boolean): Int {
        val meshExit = if (previous > 0) .16 else BlueprintDetailZoom
        val titleExit = if (previous == 2) .39 else BlueprintMapTitleZoom
        previous = when {
            (map || dense) && zoom < meshExit -> 0
            map && zoom < titleExit -> 1
            else -> 2
        }
        return previous
    }
}

internal data class MarkerPolicy(
    val minZoom: Double,
    val minSize: Double,
    val priority: Set<Int>,
    val pinned: Set<Int>,
    val retained: Set<String>,
    val identity: (Int) -> String,
) {
    fun eligible(box: Bounds, index: Int, zoom: Double): Boolean {
        val held = retained.isNotEmpty() && identity(index) in retained
        val threshold = if (held) minSize * (22.0 / 24.0) else minSize
        if (zoom < minZoom * (if (held) .9 else 1.0)) return false
        if (!box.width.isFinite() || !box.height.isFinite() || box.width <= 0 || box.height <= 0) return false
        return index in pinned || minOf(box.width, box.height) * zoom >= threshold
    }
}

/** A retained marker can survive small movements, but always loses to a nearer new marker beyond the margin. */
internal fun MarkerPolicy.select(
    boxes: List<Bounds>,
    view: Viewport,
    canvas: IntSize,
    density: Float,
    reach: Double,
    limit: Int,
): List<Int> {
    if (limit <= 0 || canvas.width <= 0 || canvas.height <= 0 || density <= 0 || !density.isFinite()) return emptyList()
    val scale = view.zoom
    if (!scale.isFinite() || scale <= 0 || !view.x.isFinite() || !view.y.isFinite()) return emptyList()
    val centerX = (canvas.width / 2.0 - view.x) / scale
    val centerY = (canvas.height / 2.0 - view.y) / scale
    val halfWidth = canvas.width * (.5 + reach) / scale
    val halfHeight = canvas.height * (.5 + reach) / scale
    val candidates = ArrayList<Int>()
    for (index in boxes.indices) {
        val box = boxes[index]
        if (box.x >= centerX + halfWidth || box.x + box.width <= centerX - halfWidth) continue
        if (box.y >= centerY + halfHeight || box.y + box.height <= centerY - halfHeight) continue
        if (box.x.isFinite() && box.y.isFinite() && eligible(box, index, scale / density)) candidates += index
    }
    val cap = minOf(limit, MaxVisibleMarkers)
    candidates.sortWith(
        compareBy<Int> { it !in priority }
            .thenBy { it !in pinned }
            .thenBy { index ->
                val box = boxes[index]
                val distance = abs(box.x + box.width / 2 - centerX) + abs(box.y + box.height / 2 - centerY)
                distance - if (identity(index) in retained) 12.0 * density / scale else 0.0
            }.thenBy(identity),
    )
    return candidates.take(cap)
}
