package dev.shibasis.reaktor.blueprint.product

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.canvas.Area
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.time.TimeSource

private class MinimapFrame(val extent: Area) {
    var scale = 0.0
    var left = 0.0
    var top = 0.0

    fun fit(width: Float, height: Float) {
        scale = min(width / extent.width, height / extent.height)
        left = (width - extent.width * scale) / 2
        top = (height - extent.height * scale) / 2
    }

    fun at(x: Double, y: Double) = Offset(((x - extent.x) * scale + left).toFloat(), ((y - extent.y) * scale + top).toFloat())

    fun extent(width: Double, height: Double) = Size(max(width * scale, 1.0).toFloat(), max(height * scale, 1.0).toFloat())

    fun world(at: Offset) = Pair(extent.x + (at.x - left) / scale, extent.y + (at.y - top) / scale)

    companion object {
        fun of(layout: BlueprintLayout<*>): MinimapFrame? {
            val boxes: List<Bounds> = layout.frames.ifEmpty { layout.cards.values.toList() }
            if (boxes.isEmpty()) return null
            val left = boxes.minOf { it.x }
            val top = boxes.minOf { it.y }
            val width = max(boxes.maxOf { it.x + it.width } - left, 1.0)
            val height = max(boxes.maxOf { it.y + it.height } - top, 1.0)
            return MinimapFrame(Area(left, top, width, height))
        }
    }
}

private class MinimapCards(val cards: List<Card>, val tone: IntArray, val colors: List<Color>) {
    companion object {
        fun of(layout: BlueprintLayout<*>, tones: Map<String, Color>, muted: Color): MinimapCards {
            val list = layout.cards.values.toList()
            val colors = ArrayList<Color>()
            val index = HashMap<Color, Int>()
            val tone = IntArray(list.size) { i ->
                val color = tones[list[i].id] ?: muted
                index.getOrPut(color) {
                    colors += color
                    colors.lastIndex
                }
            }
            return MinimapCards(list, tone, colors)
        }
    }
}

internal class MinimapTrace {
    var records = 0
        private set
    var blocks = 0
        private set
    val frameNanos = ArrayList<Long>()

    fun recorded(count: Int) {
        records++
        blocks = count
    }

    fun drew(nanos: Long) {
        frameNanos += nanos
    }
}

private class MinimapPainter(
    val layout: BlueprintLayout<*>,
    val frame: MinimapFrame,
    val state: GraphCanvasState,
    val appearance: SurfaceGraphAppearance,
    val cards: MinimapCards,
    val selected: String?,
    val layer: GraphicsLayer,
    val trace: MinimapTrace?,
) {
    fun paint(scope: CacheDrawScope): DrawResult = with(scope) {
        frame.fit(size.width, size.height)
        val corner = CornerRadius(8.dp.toPx())
        val edge = 1.dp.toPx()
        val raster = raster(MinimapCell.dp.toPx())
        val pixels = IntSize(ceil(size.width).toInt().coerceAtLeast(1), ceil(size.height).toInt().coerceAtLeast(1))
        layer.record(this, layoutDirection, pixels) {
            drawRoundRect(appearance.card, cornerRadius = corner)
            val faint = appearance.text.copy(alpha = .06f)
            layout.frames.filter { it.parent == null }.forEach { box ->
                drawRect(faint, frame.at(box.x, box.y), frame.extent(box.width, box.height))
            }
            blocks(raster)
            selected?.let { layout.cards[it] }?.let { card ->
                val box = frame.extent(card.width, card.height)
                drawRect(appearance.selected, frame.at(card.x, card.y), Size(max(box.width, 4f), max(box.height, 4f)))
            }
            val inner = Size(size.width - edge, size.height - edge)
            drawRoundRect(appearance.line, Offset(edge / 2, edge / 2), inner, corner, Stroke(edge))
        }
        trace?.recorded(raster.count)
        val seenStroke = Stroke(1.5.dp.toPx())
        onDrawBehind {
            val started = TimeSource.Monotonic.markNow()
            drawLayer(layer)
            state.seen()?.takeIf { frame.scale > 0 }?.let { seen ->
                clipRect(edge, edge, size.width - edge, size.height - edge) {
                    val outline = frame.extent(seen.width, seen.height)
                    drawRect(appearance.selected, frame.at(seen.x, seen.y), outline, style = seenStroke)
                }
            }
            trace?.drew(started.elapsedNow().inWholeNanoseconds)
        }
    }

    private fun raster(cell: Float): MinimapRaster {
        val columns = max(1, ceil(frame.extent.width * frame.scale / cell).toInt())
        val rows = max(1, ceil(frame.extent.height * frame.scale / cell).toInt())
        return MinimapRaster.of(cards.cards, cards.tone, cards.colors.size, frame.extent, columns, rows)
    }

    private fun DrawScope.blocks(raster: MinimapRaster) {
        val width = frame.extent.width * frame.scale / raster.columns
        val height = frame.extent.height * frame.scale / raster.rows
        raster.blocks.forEachIndexed { tone, quads ->
            if (quads.isEmpty()) return@forEachIndexed
            val path = Path()
            for (at in quads.indices step 4) {
                val left = (frame.left + quads[at + 2] * width).toFloat()
                val top = (frame.top + quads[at] * height).toFloat()
                val right = (frame.left + quads[at + 3] * width).toFloat()
                val bottom = (frame.top + quads[at + 1] * height).toFloat()
                path.addRect(Rect(left, top, right, bottom))
            }
            drawPath(path, cards.colors[tone].copy(alpha = .75f))
        }
    }

    fun aim(at: Offset) {
        if (frame.scale <= 0) return
        val (x, y) = frame.world(at)
        state.look(x, y, state.zoom)
    }
}

/** A small copy of the map with the part in view marked. It steps aside while it would tell nothing new. */
@Composable
fun SurfaceGraphMinimap(layout: BlueprintLayout<*>, state: GraphCanvasState, appearance: SurfaceGraphAppearance, modifier: Modifier = Modifier,
    tones: Map<String, Color> = emptyMap(), selected: String? = null) {
    val frame = remember(layout) { MinimapFrame.of(layout) }
    val helps by remember(state, frame) { derivedStateOf { frame != null && MinimapRule.helps(state, frame.extent) } }
    if (helps) GraphMinimap(layout, state, appearance, modifier, tones, selected)
}

/** When a minimap is worth its place: in a wide view that is well inside a map it cannot show all of. */
internal object MinimapRule {
    val LeastWidth = 900.dp
    private const val Overview = 1.15

    fun helps(state: GraphCanvasState, whole: Bounds): Boolean {
        val width = state.flow.canvasSize.width / state.density
        val overview = state.fitZoom(whole) ?: return false
        return helps(width.dp, state.zoom, overview)
    }

    fun helps(width: Dp, zoom: Double, overview: Double): Boolean = width >= LeastWidth && zoom > overview * Overview
}

@Composable
internal fun GraphMinimap(
    layout: BlueprintLayout<*>,
    state: GraphCanvasState,
    appearance: SurfaceGraphAppearance,
    modifier: Modifier = Modifier,
    tones: Map<String, Color> = emptyMap(),
    selected: String? = null,
    trace: MinimapTrace? = null,
) {
    val frame = remember(layout) { MinimapFrame.of(layout) } ?: return
    val cards = remember(layout, tones, appearance.muted) { MinimapCards.of(layout, tones, appearance.muted) }
    val graphics = LocalGraphicsContext.current
    val layer = remember(graphics) { graphics.createGraphicsLayer() }
    DisposableEffect(graphics, layer) { onDispose { graphics.releaseGraphicsLayer(layer) } }
    val painter = remember(frame, state, appearance, cards, selected, layer, trace) {
        MinimapPainter(layout, frame, state, appearance, cards, selected, layer, trace)
    }
    val paint = remember(painter) { { scope: CacheDrawScope -> painter.paint(scope) } }
    Box(
        modifier.size(MinimapWidth.dp, MinimapHeight.dp)
            .semantics { contentDescription = "Minimap" }
            .pointerInput(painter) { detectTapGestures { painter.aim(it) } }
            .pointerInput(painter) {
                detectDragGestures { change, _ ->
                    change.consume()
                    painter.aim(change.position)
                }
            }
            .drawWithCache(paint),
    )
}

private const val MinimapWidth = 208
private const val MinimapHeight = 128
private const val MinimapCell = 1f
