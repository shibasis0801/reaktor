package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.toArgb
import dev.shibasis.reaktor.blueprint.BlueprintRim
import dev.shibasis.reaktor.blueprint.StrokePattern
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker
import kotlin.math.max

/**
 * Draws the edge of a card that tells the card's state. Each state has a pattern of its own next to its colour, so that
 * it can be told apart without colour: whole, dashed, dotted, or broken at the top and the bottom.
 */
internal class RimSculptor(private val pen: SurfaceGraphStroker) {
    /** Strokes the silhouette the pen has traced. */
    fun draw(mesh: SurfaceGraphMesh, rim: BlueprintRim, box: SculptBox) {
        val half = max(Width * box.zoom, box.pixel * LeastPixels) / 2
        val color = rim.color.toArgb()
        val pattern = rim.stroke.dashPattern()
        when {
            rim.open -> {
                val gap = box.length(Gap)
                val toMiddle = pen.startX - (box.left + box.right) / 2
                val halfway = pen.perimeter / 2
                pen.dashes(mesh, half, box.pixel, color, box.strength, halfway - gap, gap, gap / 2 - toMiddle)
            }
            pattern == null || rim.stroke == StrokePattern.Double ->
                pen.outline(mesh, half, box.pixel, color, box.strength)
            else -> {
                val (on, off) = pattern
                val scale = max(box.length(Scale), half)
                pen.dashes(mesh, half, box.pixel, color, box.strength, on * scale, off * scale)
            }
        }
    }

    private companion object {
        const val Width = 2.6f
        const val LeastPixels = 1.6f
        const val Gap = 44f

        /** A rim is thicker than a wire, so its dashes are longer by the same share. */
        const val Scale = 1.7f
    }
}
