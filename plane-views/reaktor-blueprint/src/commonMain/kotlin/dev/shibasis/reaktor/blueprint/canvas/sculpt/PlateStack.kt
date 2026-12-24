package dev.shibasis.reaktor.blueprint.canvas.sculpt

import dev.shibasis.reaktor.blueprint.BlueprintPlate
import kotlin.math.floor
import kotlin.math.max

/**
 * Where the parts of a plate lie on screen, counted from its top left corner in surface units.
 *
 * From the middle distance a plate fills from both ends: the title from the top, the bar and the footnotes from the
 * bottom. A page gives every part a place of its own, so that its rows stay where they are when the card opens.
 */
internal class PlateStack private constructor(
    val zoom: Float,

    /** Clear space beside the text. */
    val side: Float,

    /** Where the title starts, and where the title and the lines below it must end. */
    val top: Float,
    val wordsBottom: Float,

    /** Middle of the line of footnotes. */
    val footnotes: Float,
    val barTop: Float,
    val barHeight: Float,
    val page: Boolean,
) {
    /** How many lines of [line] units fit between the title's top and the bar. */
    fun lines(line: Float): Int = max(1, floor((wordsBottom - top + Slack) / line).toInt())

    fun rowMiddle(row: Int): Float = BlueprintPlate.rowMiddle(row).toFloat() * zoom

    val rowHeight: Float get() = BlueprintPlate.RowPitch.toFloat() * zoom

    companion object {
        /** Height of a line of text at the smallest size. */
        const val Line = 14f

        private const val Side = 14f
        private const val SideFloor = 6f
        private const val EdgeFloor = 4f
        private const val PlateEdge = 9f
        private const val PageTop = 8f
        private const val PageWords = 80f
        private const val PageBar = 105f
        private const val Bar = 4.5f
        private const val BarFloor = 3f
        private const val Gap = 3f

        /** Rounding never costs a line of text. */
        private const val Slack = 0.75f

        fun plate(zoom: Float): PlateStack {
            val edge = max(EdgeFloor, PlateEdge * zoom)
            val middle = BlueprintPlate.Height.toFloat() * zoom - edge - Line / 2
            val height = max(BarFloor, Bar * zoom)
            val bar = middle - Line / 2 - Gap - height
            return PlateStack(zoom, side(zoom), edge, bar - Gap, middle, bar, height, page = false)
        }

        fun page(zoom: Float): PlateStack = PlateStack(
            zoom, side(zoom), PageTop * zoom, PageWords * zoom, BlueprintPlate.PortLine.toFloat() * zoom,
            PageBar * zoom, max(BarFloor, Bar * zoom), page = true,
        )

        private fun side(zoom: Float) = max(SideFloor, Side * zoom)
    }
}
