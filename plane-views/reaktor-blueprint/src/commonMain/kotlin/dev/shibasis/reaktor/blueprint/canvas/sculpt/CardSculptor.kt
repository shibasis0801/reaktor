package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintCardShape
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker
import kotlin.math.max
import kotlin.math.min

/** Builds card bodies as shared mesh, so that a whole map of them costs one draw. Text is painted separately. */
internal class CardSculptor(private val pen: SurfaceGraphStroker, private val palette: SculptPalette) {
    private val ring = RingSculptor(pen, palette)
    private val rim = RimSculptor(pen)
    private var tint = 0f

    /**
     * Draws the body of a card. A [tint] sets how much of the card's tone its fill takes on. A card that is not
     * [dressed] gets no ring and no alert, because something else shows them.
     */
    fun draw(mesh: SurfaceGraphMesh, look: BlueprintCardLook, box: SculptBox, tint: Float? = null, dressed: Boolean = true) {
        this.tint = tint ?: if (palette.light) 0.025f else 0.05f
        val cut = cutOf(look.shape)
        shadow(mesh, box, cut)
        if (look.shape == BlueprintCardShape.Stack) stack(mesh, look, box)
        body(mesh, look, box, cut)
        border(mesh, look, box, cut)
        if (!dressed) return
        look.ring?.takeIf { SculptSpec.showsRing(box.zoom, it.arcs.isEmpty()) }?.let {
            ring.draw(mesh, it, box, centered = look.isTitleOnly())
        }
        look.alert?.let { alert(mesh, it.text, it.color, box) }
    }

    private fun cutOf(shape: BlueprintCardShape): Int = when (shape) {
        BlueprintCardShape.CutCorner -> TopRight
        BlueprintCardShape.Chamfered -> TopRight or BottomRight or BottomLeft or TopLeft
        else -> 0
    }

    private fun trace(box: SculptBox, inset: Float, cut: Int) =
        pen.silhouette(box, inset, cut, box.length(SculptSpec.Radius))

    private fun shadow(mesh: SurfaceGraphMesh, box: SculptBox, cut: Int) {
        val soft = box.length(ShadowSoftness)
        if (soft < box.pixel * 2) return
        below.place(box.left, box.top + box.length(ShadowDrop), box.right, box.bottom + box.length(ShadowDrop))
        below.scale(box.zoom, box.pixel)
        trace(below, 0f, cut)
        pen.fill(mesh, soft, faded(palette.shadow, box), min(box.width, box.height))
    }

    private fun stack(mesh: SurfaceGraphMesh, look: BlueprintCardLook, box: SculptBox) {
        for (sheet in 2 downTo 1) {
            val side = box.length(StackInset * sheet)
            val drop = box.length(StackDrop * sheet, box.pixel * sheet)
            val top = box.bottom - box.length(SculptSpec.Radius * 2)
            below.place(box.left + side, top, box.right - side, box.bottom + drop)
            below.scale(box.zoom, box.pixel)
            trace(below, 0f, 0)
            pen.fill(mesh, box.pixel, faded(lerp(fillOf(look), look.tone, 0.12f * sheet), box), below.height)
            trace(below, 0f, 0)
            pen.outline(mesh, hairline(box), box.pixel, look.tone.toArgb(), 0.34f * box.strength)
        }
    }

    private fun body(mesh: SurfaceGraphMesh, look: BlueprintCardLook, box: SculptBox, cut: Int) {
        val extent = min(box.width, box.height)
        trace(box, 0f, cut)
        if (look.shape == BlueprintCardShape.Spine) {
            pen.fill(mesh, box.pixel, faded(look.tone, box), extent)
            page.place(box.left + box.length(SculptSpec.Spine, box.pixel * 1.5f), box.top, box.right, box.bottom)
            page.scale(box.zoom, box.pixel)
            pen.silhouette(page, 0f, 0, box.length(SculptSpec.Radius * 0.6f))
        }
        pen.fill(mesh, box.pixel, faded(fillOf(look), box), extent)
        if (palette.light || box.zoom < HighlightZoom) return
        val inset = box.length(SculptSpec.Radius)
        val line = box.top + max(box.pixel, box.length(1.25f))
        pen.clear()
        pen.point(box.left + inset, line)
        pen.point(box.right - if (cut and TopRight != 0) box.length(SculptSpec.Slice) else inset, line)
        pen.stroke(mesh, max(box.pixel, box.zoom) / 2, box.pixel, Color.White.toArgb(), 0.09f * box.strength)
    }

    private fun border(mesh: SurfaceGraphMesh, look: BlueprintCardLook, box: SculptBox, cut: Int) {
        look.rim?.let {
            trace(box, 0f, cut)
            rim.draw(mesh, it, box)
            if (!look.selected && look.outline == null) return
        }
        val strong = look.selected || look.outline != null
        val color = if (look.selected) palette.accent else look.outline ?: lerp(palette.line, look.tone, 0.45f)
        val alpha = if (strong) 1f else if (palette.light) 0.46f else 0.52f
        val half = if (strong) max(box.zoom, box.pixel * 1.5f) else hairline(box)
        trace(box, if (look.rim == null) 0f else -box.length(RimClearance), cut)
        pen.outline(mesh, half, box.pixel, color.toArgb(), alpha * box.strength)
    }

    private fun alert(mesh: SurfaceGraphMesh, text: String, color: Color, box: SculptBox) {
        val height = box.length(SculptSpec.AlertHeight, AlertFloor)
        val right = box.right - box.length(SculptSpec.TextRight - 4f)
        val middle = box.top + box.length(SculptSpec.AlertMiddle)
        val width = max(height, box.length(alertWidth(text)))
        pen.roundRect(right - width, middle - height / 2, right, middle + height / 2, height / 2, box.pixel / 5)
        pen.fill(mesh, box.pixel, faded(color, box), height)
    }

    private fun fillOf(look: BlueprintCardLook): Color =
        lerp(look.fill ?: palette.card, look.tone, tint)

    /** Strength mixes a solid fill towards the canvas, so a quiet card still covers the wires behind it. */
    private fun faded(color: Color, box: SculptBox): Int =
        if (color.alpha < 1f) color.copy(alpha = color.alpha * box.strength).toArgb()
        else lerp(palette.canvas, color, box.strength).toArgb()

    private fun hairline(box: SculptBox) = max(box.zoom, box.pixel) / 2

    companion object {
        private const val ShadowDrop = 2f
        private const val ShadowSoftness = 9f
        private const val StackInset = 7f
        private const val StackDrop = 4f
        private const val HighlightZoom = 0.3f
        private const val AlertFloor = 6f

        /** How far outside a rim the outline of a chosen card lies. */
        private const val RimClearance = 5f
        private val below = SculptBox()
        private val page = SculptBox()

        /** Width of an alert pill around [text], in world units. */
        fun alertWidth(text: String): Float = 14f + text.length * 5.8f
    }
}
