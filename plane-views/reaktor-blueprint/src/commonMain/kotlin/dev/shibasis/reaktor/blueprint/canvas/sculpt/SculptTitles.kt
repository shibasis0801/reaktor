package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Paints card titles. Above the floor a title scales with its card. Below it the letters stay at the floor size and
 * the title wraps to the room the card has left, so zooming in never makes a title smaller.
 *
 * Measuring text is slow, so a frame measures only for as long as [FrameTime] and leaves the rest to the next one.
 * That time counts measuring alone. Titles therefore arrive within a few frames, whatever else those frames do.
 */
internal class SculptTitles(
    type: BlueprintType,
    color: Color,
    private val measure: (String, TextStyle, Float, Int) -> TextLayoutResult,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private val full = type.style(SculptSpec.TitleSize.sp, color, weight = FontWeight.SemiBold)
        .copy(lineHeight = SculptSpec.TitleLine.sp)
    private val titleOnlyStyles = SculptSpec.TitleOnlySizes.indices.map { i ->
        type.style(SculptSpec.TitleOnlySizes[i].sp, color, weight = FontWeight.SemiBold)
            .copy(lineHeight = SculptSpec.TitleOnlyLines[i].sp)
    }
    private val small = type.style(GraphPresentation.TextFloor.sp, color, weight = FontWeight.SemiBold)
        .copy(lineHeight = FloorLine.sp)
    private val texts = LinkedHashMap<Key, TextLayoutResult>()
    private val shown = HashMap<String, TextLayoutResult>()
    private var spent = Duration.ZERO
    private var refitTime = FrameTime

    /** Set when a title is still missing, or drawn from an older layout, because the frame ran out of time. */
    var late = false
        private set

    /** The font size in surface units chosen for the most recently drawn title. */
    var lastFontSize: Double = SculptSpec.TitleSize
        private set

    /** Starts a frame. A title that only needs a better fit gets less time while the map [moves]. */
    fun begin(moves: Boolean) {
        spent = Duration.ZERO
        refitTime = if (moves) MovingTime else FrameTime
        late = false
    }

    /** Draws a title on the card at [box], from [lead] pixels in, and returns the space it takes. */
    fun DrawScope.draw(title: String, box: SculptBox, lead: Float, alpha: Float, titleOnly: Boolean = false): Rect? {
        val left = box.left + lead
        val rightInset = if (titleOnly) SculptSpec.TitleOnlyRight else SculptSpec.TextRight
        val room = box.width - lead - rightInset * box.zoom
        if (room <= 0f) return null
        val floored = SculptSpec.TitleSize * box.zoom < GraphPresentation.TextFloor
        val chosen = when {
            floored -> fitted(title, room, box.height, maxLines = if (titleOnly) 3 else 2)?.let { it to GraphPresentation.TextFloor }
            titleOnly -> wholeTitleOnly(title, room / box.zoom, box.height / box.zoom).let { (res, pt) -> res to pt * box.zoom }
            else -> whole(title, room / box.zoom) to SculptSpec.TitleSize * box.zoom
        } ?: return null
        val (layout, fontSize) = chosen
        lastFontSize = fontSize
        val scale = if (floored) 1f else box.zoom
        val height = layout.size.height * scale
        val middle = if (titleOnly) box.top + box.height / 2f else box.top + SculptSpec.TitleMiddle * box.zoom
        val topPad = if (titleOnly) min(SculptSpec.TitleOnlyInsetY * box.zoom, max(1f, (box.height - height) / 2f)) else 1f
        val top = (middle - height / 2).coerceIn(box.top + topPad, max(box.top + topPad, box.bottom - height - topPad))
        clipRect(left, box.top, left + room, box.bottom) {
            if (scale == 1f) drawText(layout, topLeft = Offset(left, top), alpha = alpha)
            else scale(scale, scale, Offset(left, top)) { drawText(layout, topLeft = Offset(left, top), alpha = alpha) }
        }
        return Rect(left, top, left + layout.size.width * scale, top + height)
    }

    /**
     * Names the card at [card], in screen units, that is too small for its title, on a plate above or below it. When
     * neither place is [free], a card that [must] be named covers what is there and any other goes without.
     */
    fun DrawScope.landmark(title: String, card: Rect, plate: Color, must: Boolean, free: (Rect) -> Boolean): Rect? {
        val text = kept(Key(title, LandmarkRoom, 1), small)
        val width = text.size.width + PlateInset * 2
        val height = text.size.height + PlateInset
        val left = (card.center.x - width / 2).coerceIn(0f, max(0f, size.width - width))
        val above = Rect(left, card.top - height - PlateGap, left + width, card.top - PlateGap)
        val below = Rect(left, card.bottom + PlateGap, left + width, card.bottom + PlateGap + height)
        val spots = listOf(above, below).filter { it.top >= 0f }
        val spot = spots.firstOrNull(free) ?: spots.firstOrNull()?.takeIf { must } ?: return null
        drawRoundRect(plate, spot.topLeft, spot.size, CornerRadius(PlateInset))
        drawText(text, topLeft = Offset(spot.left + PlateInset, spot.top + PlateInset / 2))
        return spot
    }

    private fun whole(title: String, room: Float): TextLayoutResult = kept(Key(title, room.toInt(), 0), full)

    private fun wholeTitleOnly(title: String, worldRoom: Float, worldHeight: Float): Pair<TextLayoutResult, Double> {
        val roomInt = worldRoom.toInt().coerceAtLeast(1)
        val availHeight = (worldHeight - SculptSpec.TitleOnlyInsetY * 2f).coerceAtLeast(SculptSpec.TitleOnlyLines.last())
        for (tier in SculptSpec.TitleOnlySizes.indices) {
            val lineH = SculptSpec.TitleOnlyLines[tier]
            val cap = min(SculptSpec.TitleOnlyMaxLines[tier], (availHeight / lineH).toInt().coerceAtLeast(1))
            val layout = kept(Key(title, roomInt, cap, tier = tier + 1), titleOnlyStyles[tier])
            if (!layout.hasVisualOverflow && layout.size.height <= availHeight + 1f) {
                return layout to SculptSpec.TitleOnlySizes[tier]
            }
        }
        val last = SculptSpec.TitleOnlySizes.lastIndex
        val cap = min(SculptSpec.TitleOnlyMaxLines[last], (availHeight / SculptSpec.TitleOnlyLines[last]).toInt().coerceAtLeast(1))
        return kept(Key(title, roomInt, cap, tier = last + 1), titleOnlyStyles[last]) to SculptSpec.TitleOnlySizes[last]
    }

    private fun fitted(title: String, room: Float, height: Float, maxLines: Int = 2): TextLayoutResult? {
        val step = if (room < FineRoom) FineStep else Step
        val lines = ((height - 2f) / FloorLine).toInt().coerceIn(1, maxLines)
        val key = Key(title, (floor(room / step) * step).toInt(), lines)
        if (key.room < Step) return null
        val older = shown[title]
        if (key !in texts && spent >= (if (older == null) FrameTime else refitTime)) {
            late = true
            return older
        }
        return kept(key, small).also { shown[title] = it }
    }

    private fun kept(key: Key, style: TextStyle): TextLayoutResult {
        texts[key]?.let { return it }
        if (texts.size >= Limit) texts.remove(texts.keys.first())
        val started = clock.markNow()
        return measure(key.title, style, key.room.toFloat(), if (key.lines == 0) 2 else key.lines).also {
            texts[key] = it
            spent += started.elapsedNow()
        }
    }

    fun clear() {
        texts.clear()
        shown.clear()
    }

    /** [lines] is 0 for a title at its own size, which may take two lines, and counts the lines of a smaller one. */
    private data class Key(val title: String, val room: Int, val lines: Int, val tier: Int = 0)

    companion object {
        const val FloorLine = 14f
        private const val Step = 8f
        private const val FineStep = 4f

        /** Below this room a title is cut to a finer step, because a single letter counts. */
        private const val FineRoom = 64f
        private const val Limit = 4096
        private const val LandmarkRoom = 200
        private const val PlateInset = 6f
        private const val PlateGap = 4f

        /** The most one frame spends on measuring, and on better fits alone while the map moves. */
        private val FrameTime = 8.milliseconds
        private val MovingTime = 2.milliseconds

        /** Titles fade in while a card grows from the first of these widths on screen to the second. */
        const val GoneWidth = 38f
        const val WholeWidth = 44f

        fun opacity(width: Float): Float = min(1f, max(0f, (width - GoneWidth) / (WholeWidth - GoneWidth)))
    }
}
