package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintPlate
import dev.shibasis.reaktor.blueprint.BlueprintTier
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker

/**
 * The cards of a map with reading tiers. From afar a card is a tile in its area's colour, and landmarks name the few
 * that matter most. From the middle distance it is a plate with its whole title. Near by it is a page with rows.
 */
internal class SculptedPlates(
    pen: SurfaceGraphStroker,
    palette: SculptPalette,
    ink: SculptInk,
    type: BlueprintType,
    measure: (String, TextStyle, Float, Int) -> TextLayoutResult,
    icon: PlateIcon,
) {
    private val body = CardSculptor(pen, palette)
    private val ports = PortSculptor(pen, palette)
    private val bars = PlateSculptor(pen, palette)
    val shelf = TextShelf(measure)
    val print = PlatePrint(type, ink, palette.card, shelf, icon)
    val landmarks = PlateLandmarks(type, ink, palette.card, shelf)
    val box = SculptBox()

    /** The places of a card's parts in one tier. A card whose rows are too small to read is drawn as a plate. */
    fun stack(zoom: Float, tier: BlueprintTier): PlateStack =
        if (tier == BlueprintTier.Detail) PlateStack.page(zoom) else PlateStack.plate(zoom)

    /** Draws the card at [box]. A card partly [under] another one keeps its body and gives up its ports. */
    fun draw(
        mesh: SurfaceGraphMesh,
        card: Card,
        look: BlueprintCardLook,
        tier: BlueprintTier,
        lit: Pin?,
        under: Boolean,
    ) {
        val tile = tier == BlueprintTier.Overview
        body.draw(mesh, look, box, tint = if (tile) TileTint else null, dressed = false)
        if (tile) return bars.foot(mesh, look, box)
        bars.bar(mesh, look, box, stack(box.zoom, tier))
        if (under) return
        if (box.width < GraphPresentation.PortCard) return ports.strips(mesh, card, look, box, lit)
        ports.draw(mesh, card, look, box, lit, rowPorts = RowPorts)
    }

    /** The row of a page [y] world units below its top, or null between and beside the rows. */
    fun rowAt(y: Double): Int? =
        ((y - BlueprintPlate.RowsTop) / BlueprintPlate.RowPitch).takeIf { it >= 0 }?.toInt()

    private companion object {
        /** How much of its area's colour a tile takes on. */
        const val TileTint = 0.34f

        /** Size of the ports beside single rows, against those that gather the wires of a whole card. */
        const val RowPorts = 0.5f
    }
}
