package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The card being drawn: its box in surface units, the zoom, and one [pixel] of the screen in the same units. A
 * hairline is measured in pixels. Any other size is not, so that a map looks the same whatever the screen's density.
 * Reused from card to card.
 */
internal class SculptBox {
    var left = 0f
        private set
    var top = 0f
        private set
    var right = 0f
        private set
    var bottom = 0f
        private set
    var zoom = 1f
        private set
    var pixel = 1f
        private set

    /** How strongly this card is drawn: 1, or less when attention is elsewhere. */
    var strength = 1f

    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun place(left: Float, top: Float, right: Float, bottom: Float) {
        this.left = left
        this.top = top
        this.right = right
        this.bottom = bottom
    }

    fun scale(zoom: Float, pixel: Float) {
        this.zoom = zoom
        this.pixel = pixel
    }

    /** A length in world units, and never thinner than [floor]. */
    fun length(world: Float, floor: Float = 0f): Float = max(world * zoom, floor)
}

/** The theme colours a sculpted card is made of. */
internal class SculptPalette(
    val card: Color,
    val canvas: Color,
    val line: Color,
    val accent: Color,
    val shadow: Color,
    val light: Boolean,
)

/** World measurements of a sculpted card. A closed card is 272 by 92. */
internal object SculptSpec {
    const val Radius = 10f
    const val Slice = 14f
    const val Spine = 5f

    const val RingX = 42f
    const val RingY = 28f
    const val RingSize = 22f
    const val IconSize = 12f

    /** An icon without a ring around it takes most of the ring's place. */
    const val LoneIconSize = 19f
    const val IconFloor = 6.5f

    const val TextLeft = 62f
    const val TextRight = 32f
    const val TitleOnlyRight = 18f
    const val TitleOnlyInsetY = 8f
    const val TitleMiddle = 28f
    const val TitleSize = 13.0
    const val TitleLine = 17f
    val TitleOnlySizes = listOf(16.5, 14.5, 13.0)
    val TitleOnlyLines = listOf(20.5f, 18.0f, 16.5f)
    val TitleOnlyMaxLines = listOf(2, 3, 3)
    const val MetaTop = 47f
    const val NoteTop = 65f
    const val PrintSize = 11.0

    const val AlertHeight = 16f
    const val AlertMiddle = 75f
    const val CountInset = 13f

    const val ClosedHeight = 92f

    /** Rows of an open card start below its header, which is as tall as the closed card. */
    const val HeaderRows = 5

    /** Whether a ring is large enough to draw. An empty one waits until its icon can be read. */
    fun showsRing(zoom: Float, empty: Boolean): Boolean = RingSize * zoom >= ringFloor(empty)

    private fun ringFloor(empty: Boolean): Float = if (empty) 12f else 9f

    /**
     * Where a title starts, in surface units. A ring too small to draw gives its place to the title, and the title
     * is clear of the ring by the time the ring appears.
     */
    fun lead(zoom: Float, emptyRing: Boolean): Float {
        val near = Spine * zoom + EdgeGap
        val share = 1f - ((ringFloor(emptyRing) - RingSize * zoom) / RingApproach).coerceIn(0f, 1f)
        return near + (TextLeft * zoom - near) * share
    }

    private const val EdgeGap = 4f
    private const val RingApproach = 3f
}

internal fun BlueprintCardLook.isTitleOnly(): Boolean =
    subtitle.isBlank() && eyebrow.isNullOrBlank() && alert == null && rows.isEmpty()

/** Traces a box clockwise from its top right corner. Corners in [cut] are sliced off, the others are rounded. */
internal fun SurfaceGraphStroker.silhouette(box: SculptBox, inset: Float, cut: Int, radius: Float) {
    clear()
    val left = box.left + inset
    val top = box.top + inset
    val right = box.right - inset
    val bottom = box.bottom - inset
    val room = min(right - left, bottom - top) / 2
    val round = (radius - inset).coerceIn(0f, max(room, 0f))
    val slice = min(box.length(SculptSpec.Slice), max(room, 0f))
    corner(right, top, if (cut and TopRight != 0) slice else round, 0, cut and TopRight != 0)
    corner(right, bottom, if (cut and BottomRight != 0) slice else round, 1, cut and BottomRight != 0)
    corner(left, bottom, if (cut and BottomLeft != 0) slice else round, 2, cut and BottomLeft != 0)
    corner(left, top, if (cut and TopLeft != 0) slice else round, 3, cut and TopLeft != 0)
}

private fun SurfaceGraphStroker.corner(x: Float, y: Float, size: Float, turn: Int, sliced: Boolean) {
    val inX = if (turn < 2) -1f else 1f
    val inY = if (turn == 0 || turn == 3) 1f else -1f
    if (sliced || size < 0.75f) {
        if (turn % 2 == 0) point(x + inX * size, y) else point(x, y + inY * size)
        if (turn % 2 == 0) point(x, y + inY * size) else point(x + inX * size, y)
        return
    }
    val steps = (sqrt(size) * 1.5f).toInt().coerceIn(2, 8)
    val start = -PI / 2 + turn * PI / 2
    for (step in 0..steps) {
        val angle = start + PI / 2 * step / steps
        point(x + inX * size + size * cos(angle).toFloat(), y + inY * size + size * sin(angle).toFloat())
    }
}

internal const val TopRight = 1
internal const val BottomRight = 2
internal const val BottomLeft = 4
internal const val TopLeft = 8
