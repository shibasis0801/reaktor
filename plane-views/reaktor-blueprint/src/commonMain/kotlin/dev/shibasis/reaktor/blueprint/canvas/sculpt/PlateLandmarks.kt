package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import kotlin.math.max
import kotlin.math.min

/**
 * A card that may be named on a map seen from afar. [tile] is the card and [area] the room its label may use, both in
 * surface units from the map's origin, so that neither changes while the map moves.
 */
internal class LandmarkSite(val card: Int, val title: String, val tone: Color, val tile: Rect, val area: Rect?)

/** A site's label, laid out at [box] in the coordinates of its site. */
internal class Landmark(val site: LandmarkSite, val text: ShelvedText, val box: Rect)

/**
 * Names the cards that matter most on a map seen from afar, each on a label that grows out of its own tile. Labels
 * never overlap, and a title that is cut off is never shown. Which labels fit depends on the zoom alone, so a map that
 * is dragged keeps the names it has.
 */
internal class PlateLandmarks(
    type: BlueprintType,
    private val ink: SculptInk,
    private val ground: Color,
    private val shelf: TextShelf,
) {
    private val name = TextKind(type, GraphPresentation.TextFloor.toFloat(), FontWeight.SemiBold)
    private var planned: Pair<Any, List<Landmark>>? = null

    /** Places [sites] in their order, first come first served. The plan is kept while its [key] is the same. */
    fun plan(key: Any, sites: () -> List<LandmarkSite>): List<Landmark> {
        planned?.let { (known, labels) -> if (known == key) return labels }
        val labels = ArrayList<Landmark>()
        fun free(spot: Rect) = labels.none { it.box.overlaps(spot.inflate(Apart)) }
        for (site in sites()) place(site, ::free)?.let(labels::add)
        if (!shelf.late) planned = key to labels
        return labels
    }

    /** The label of one card, which gets the best spot whatever else is written there. */
    fun only(site: LandmarkSite): Landmark? = place(site) { true }

    private fun place(site: LandmarkSite, free: (Rect) -> Boolean): Landmark? {
        val room = min(LabelRoom, (site.area?.width ?: LabelRoom) - Inset * 2)
        val text = shelf.place(site.title, name, 1f, room, LabelLines)?.takeUnless(ShelvedText::cut) ?: return null
        val wide = text.width + Inset * 2
        val tall = text.height + Rise * 2
        val spot = Shifts.asSequence()
            .map { (across, down) -> site.tile.center + Offset(across * wide, down * tall) }
            .map { Rect(it.x - wide / 2, it.y - tall / 2, it.x + wide / 2, it.y + tall / 2) }
            .map { box -> site.area?.let(box::within) ?: box }
            .firstOrNull { it.overlaps(site.tile) && free(it) } ?: return null
        return Landmark(site, text, spot)
    }

    /** Draws [label] with the map's origin at [origin]. A [strong] label stands out from the others. */
    fun DrawScope.draw(label: Landmark, origin: Offset, strong: Boolean, alpha: Float) {
        val box = label.box.translate(origin)
        val corner = CornerRadius(Corner)
        val tone = label.site.tone
        drawRoundRect(lerp(ground, tone, LabelTint), box.topLeft, box.size, corner)
        val edge = if (strong) ink.accent else tone.copy(alpha = EdgeStrength * alpha)
        drawRoundRect(edge, box.topLeft, box.size, corner, style = Stroke(if (strong) StrongEdge else 1f))
        with(label.text) { draw(box.topLeft + Offset(Inset, Rise), ink.strong, alpha) }
    }

    private companion object {
        const val LabelRoom = 176f
        const val LabelLines = 3
        const val Inset = 7f
        const val Rise = 3f
        const val Corner = 5f
        const val Apart = 3f
        const val LabelTint = 0.14f
        const val EdgeStrength = 0.6f
        const val StrongEdge = 1.6f

        /** Where a label may go, in its own widths and heights from the middle of its tile. */
        val Shifts = listOf(
            0f to 0f, 0f to 0.5f, 0f to -0.5f,
            0.3f to 0f, -0.3f to 0f, 0.3f to 0.5f, -0.3f to 0.5f, 0.3f to -0.5f, -0.3f to -0.5f,
        )
    }
}

/** This box moved into [area] as far as it fits. */
private fun Rect.within(area: Rect): Rect {
    val x = left.coerceIn(area.left, max(area.left, area.right - width))
    val y = top.coerceIn(area.top, max(area.top, area.bottom - height))
    return Rect(x, y, x + width, y + height)
}
