package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * One kind of text on a card, [size] world units tall. It scales with its card. Where that would make it smaller than
 * [GraphPresentation.TextFloor] the letters keep the floor size, and the words wrap to the room that is left.
 * [indent] leaves space for a mark before the first word, counted in letters' heights.
 */
internal class TextKind(
    type: BlueprintType,
    val size: Float,
    weight: FontWeight = FontWeight.Normal,
    lead: Float = 1.27f,
    private val indent: Float = 0f,
) {
    val full: TextStyle = style(type, size, weight, size * lead)
    val least: TextStyle = style(type, Floor, weight, PlateStack.Line)

    /** Height of the letters on screen. */
    fun height(zoom: Float): Float = max(size * zoom, Floor)

    fun floored(zoom: Float): Boolean = size * zoom < Floor

    private fun style(type: BlueprintType, size: Float, weight: FontWeight, line: Float) =
        type.style(size.sp, Color.White, weight = weight)
            .copy(lineHeight = line.sp, textIndent = TextIndent(firstLine = (indent * size).sp))

    private companion object {
        const val Floor = GraphPresentation.TextFloor.toFloat()
    }
}

/** Text that was laid out for a card, and the [scale] it is drawn at. */
internal class ShelvedText(val layout: TextLayoutResult, val scale: Float) {
    val width: Float get() = layout.size.width * scale
    val height: Float get() = layout.size.height * scale
    val cut: Boolean get() = layout.hasVisualOverflow

    fun DrawScope.draw(at: Offset, color: Color, alpha: Float) {
        if (scale == 1f) return drawText(layout, color, at, alpha)
        scale(scale, scale, at) { drawText(layout, color, at, alpha) }
    }
}

/**
 * Keeps measured text from frame to frame. Measuring is slow, so a frame measures for as long as [FrameTime] and leaves
 * the rest to the next one. Until then a text shows its older layout, or nothing when it never had one.
 */
internal class TextShelf(
    private val measure: (String, TextStyle, Float, Int) -> TextLayoutResult,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private val texts = LinkedHashMap<Key, TextLayoutResult>()
    private val shown = HashMap<Pair<String, TextKind>, Key>()
    private var spent = Duration.ZERO
    private var refitTime = FrameTime

    /** Set when a text is missing or out of date because the frame ran out of time. */
    var late = false
        private set

    /** Starts a frame. A text that only needs a better fit gets less time while the map [moves]. */
    fun begin(moves: Boolean) {
        spent = Duration.ZERO
        refitTime = if (moves) MovingTime else FrameTime
        late = false
    }

    /** Lays [text] out in [room] surface units. Null when it has no room at all, or has to wait for its first turn. */
    fun place(text: String, kind: TextKind, zoom: Float, room: Float, lines: Int = 1): ShelvedText? {
        if (text.isBlank()) return null
        val floored = kind.floored(zoom)
        val step = if (room < FineRoom) FineStep else Step
        val space = if (floored) (floor(room / step) * step).toInt() else (room / zoom).roundToInt()
        if (space < Step) return null
        val key = shelve(Key(text, kind, floored, space, lines)) ?: return null
        val layout = texts[key] ?: return null
        return ShelvedText(layout, if (key.floored) 1f else zoom)
    }

    /** Lays [text] out on one line of its own length. */
    fun line(text: String, kind: TextKind, zoom: Float): ShelvedText? =
        place(text, kind, zoom, if (kind.floored(zoom)) WholeLine else WholeLine * zoom)

    /** Measures a text unless it is kept already. Out of time, it answers with the one shown last. */
    private fun shelve(key: Key): Key? {
        val name = key.text to key.kind
        if (key !in texts) {
            val older = shown[name]?.takeIf(texts::containsKey)
            if (spent >= if (older == null) FrameTime else refitTime) {
                late = true
                return older
            }
            keep(key)
        }
        shown[name] = key
        return key
    }

    private fun keep(key: Key) {
        if (texts.size >= Limit) texts.remove(texts.keys.first())
        val started = clock.markNow()
        val style = if (key.floored) key.kind.least else key.kind.full
        texts[key] = measure(key.text, style, key.room.toFloat(), key.lines)
        spent += started.elapsedNow()
    }

    fun clear() {
        texts.clear()
        shown.clear()
    }

    private data class Key(
        val text: String,
        val kind: TextKind,
        val floored: Boolean,
        val room: Int,
        val lines: Int,
    )

    private companion object {
        const val Step = 8f
        const val FineStep = 4f

        /** Below this room text is cut to a finer step, because a single letter counts. */
        const val FineRoom = 64f
        const val Limit = 4096
        const val WholeLine = 480f
        val FrameTime = 8.milliseconds
        val MovingTime = 2.milliseconds
    }
}
