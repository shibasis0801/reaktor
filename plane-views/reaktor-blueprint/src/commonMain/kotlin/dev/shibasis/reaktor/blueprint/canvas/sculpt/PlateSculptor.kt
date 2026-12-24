package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintRingArc
import dev.shibasis.reaktor.blueprint.BlueprintRingMark
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker
import kotlin.math.max

/**
 * Draws a card's progress as a bar in the shared mesh. A card with a ring shows the ring's arcs one after another, so
 * that measured work and work the reader only marked stay apart. A tile seen from afar has a bar only once it is begun.
 */
internal class PlateSculptor(private val pen: SurfaceGraphStroker, private val palette: SculptPalette) {
    fun bar(mesh: SurfaceGraphMesh, look: BlueprintCardLook, box: SculptBox, stack: PlateStack) {
        val top = box.top + stack.barTop
        val left = box.left + stack.side
        val width = box.width - stack.side * 2
        piece(mesh, left, top, width, stack.barHeight, palette.line.copy(alpha = Track * box.strength), box)
        parts(look, left, width) { from, wide, color ->
            piece(mesh, from, top, wide, stack.barHeight, color.quiet(box), box)
        }
    }

    /** The foot of a tile, along its whole width. */
    fun foot(mesh: SurfaceGraphMesh, look: BlueprintCardLook, box: SculptBox) {
        val height = box.length(Foot, FootFloor)
        val inset = box.length(SculptSpec.Radius / 2)
        parts(look, box.left + inset, box.width - inset * 2) { from, wide, color ->
            piece(mesh, from, box.bottom - height - box.pixel, wide, height, color.quiet(box), box)
        }
    }

    private inline fun parts(look: BlueprintCardLook, left: Float, width: Float, draw: (Float, Float, Color) -> Unit) {
        var from = left
        for (arc in arcs(look)) {
            val wide = (arc.share.coerceIn(0f, 1f) * width).coerceIn(0f, left + width - from)
            if (wide <= 0f) continue
            val color = if (arc.mark == BlueprintRingMark.Solid) arc.color else arc.color.copy(alpha = Marked)
            draw(from, max(wide, Shortest), color)
            from += wide
        }
    }

    private fun arcs(look: BlueprintCardLook): List<BlueprintRingArc> {
        look.ring?.let { return it.arcs }
        val share = look.progress?.takeIf { it > 0f } ?: return emptyList()
        return listOf(BlueprintRingArc(BlueprintRingMark.Solid, share, look.tone))
    }

    private fun piece(
        mesh: SurfaceGraphMesh,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        color: Color,
        box: SculptBox,
    ) {
        pen.roundRect(left, top, left + width, top + height, height / 2, box.pixel / 5)
        pen.fill(mesh, box.pixel, color.toArgb(), height)
    }

    private fun Color.quiet(box: SculptBox) = copy(alpha = alpha * box.strength)

    private companion object {
        const val Track = 0.55f
        const val Foot = 14f
        const val FootFloor = 2f

        /** The shortest piece of a bar that can still be seen. */
        const val Shortest = 2f

        /** Strength of work that nobody measured. */
        const val Marked = 0.6f
    }
}
