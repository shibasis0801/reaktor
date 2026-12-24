package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Size
import dev.shibasis.reaktor.blueprint.BlueprintTier
import kotlin.math.max

/**
 * What a graph shows at one zoom, decided once for each frame. The painter, picking, ports, markers and semantics all
 * read this one answer, so a press always lands on what is drawn. [zoom] is logical: surface units for each world
 * unit, whatever the density of the screen.
 */
@Immutable
data class GraphPresentation(
    val zoom: Double,
    val level: Int,
    val sizeOnly: Boolean = false,

    /** How much of a card is told at this zoom, on a map with reading tiers. Other maps always tell all of it. */
    val tier: BlueprintTier = BlueprintTier.Detail,
) {
    /** Whether cards show their rows and ports, so that those can be picked. */
    val detailed: Boolean get() = level == Detail

    /** The world size that draws [size] world units of text, and never less than [TextFloor] on screen. */
    fun title(size: Double): Double = max(size, TextFloor / zoom)

    /** Opacity of secondary text set at [size] world units. It follows that text's own size on screen. */
    fun secondary(size: Double): Float =
        ((size * zoom - TextGone) / (TextFull - TextGone)).coerceIn(0.0, 1.0).toFloat()

    /** Whether a card is wide enough on screen for whole ports. A smaller one shows them as an edge strip. */
    fun ports(cardWidth: Double): Boolean = cardWidth * zoom >= PortCard

    /** Height of a port in world units: its design size, and never less than [PortFloor] on screen. */
    val portHeight: Double get() = max(PortHeight, PortFloor / zoom)

    /** Screen size of a port. Its middle is the point where its wire ends and where a press is measured from. */
    fun port(provides: Boolean): Size = portSize(zoom, provides)

    /** World width of the edge strip that stands for the ports of a card too small to show them whole. */
    val stripWidth: Double get() = max(StripWidth, StripFloor / zoom)

    /** How far from its centre, in world units, a port answers a pointer or a finger. */
    fun portReach(touch: Boolean): Double = (if (touch) PortTouch else PortPointer) / 2 / zoom

    companion object {
        const val Overview = 0
        const val Titles = 1
        const val Detail = 2

        /** Smallest title on screen. */
        const val TextFloor = 11.0

        /** Secondary text is whole from this size on screen, and gone at [TextGone]. */
        const val TextFull = 9.0
        const val TextGone = 7.0

        const val PortHeight = 14.0
        const val PortFloor = 8.0
        const val PortCard = 70.0
        const val PortPointer = 28.0
        const val StripWidth = 5.0
        const val StripFloor = 2.0
        const val PortTouch = 44.0

        /** An output is a tab with this width, half of it outside its card. */
        const val PlugWidth = 12.0

        internal fun portSize(zoom: Double, provides: Boolean): Size {
            val height = max(PortHeight * zoom, PortFloor).toFloat()
            return Size(if (provides) max(PlugWidth * zoom, PortFloor).toFloat() else height, height)
        }

        /** Every level, port and wire at any zoom: only sizes change. */
        fun whole(zoom: Double) = GraphPresentation(zoom, Detail, sizeOnly = true)
    }
}

/** How strongly wires are drawn, at every zoom. */
object WireStrength {
    const val Resting = 0.22f
    const val Trunk = 0.50f
    const val Focused = 0.90f
    const val Quiet = 0.14f
}
