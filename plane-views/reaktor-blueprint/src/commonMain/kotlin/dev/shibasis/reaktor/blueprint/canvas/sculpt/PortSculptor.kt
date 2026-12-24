package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintPinLook
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker

/**
 * Draws ports centred on the points their wires are anchored to. An input is a ring cut into the left edge, an output
 * a pointed tab on the right one, so direction reads without an arrow. A card too small for ports gets edge strips.
 */
internal class PortSculptor(private val pen: SurfaceGraphStroker, private val palette: SculptPalette) {
    private var wide = 0f
    private var tall = 0f

    /** Draws every port of a card. A port that gathers no count belongs to a single row, and is [rowPorts] as large. */
    fun draw(mesh: SurfaceGraphMesh, card: Card, look: BlueprintCardLook, box: SculptBox, lit: Pin?, rowPorts: Float = 1f) {
        eachPort(card, look) { pin, port ->
            val size = GraphPresentation.portSize(box.zoom.toDouble(), pin.provides)
            val grown = (if (pin === lit) Grown else 1f) * if (port.text.isEmpty()) rowPorts else 1f
            wide = size.width / 2 * grown
            tall = size.height / 2 * grown
            val y = box.top + pin.y.toFloat() * box.zoom
            if (pin.provides) plug(mesh, box.right, y, port, box) else socket(mesh, box.left, y, port, box)
        }
    }

    fun strips(mesh: SurfaceGraphMesh, card: Card, look: BlueprintCardLook, box: SculptBox, lit: Pin?) {
        for (provides in listOf(false, true)) for (strip in portStrips(card, look, provides)) {
            strip(mesh, strip, box, onRight = provides, grown = if (strip.pins.any { it === lit }) GrownStrip else 1f)
        }
    }

    private fun plug(mesh: SurfaceGraphMesh, x: Float, y: Float, port: BlueprintPinLook, box: SculptBox) {
        pen.clear()
        pen.point(x - wide, y - tall)
        pen.point(x + wide / 4, y - tall)
        pen.point(x + wide, y)
        pen.point(x + wide / 4, y + tall)
        pen.point(x - wide, y + tall)
        pen.outline(mesh, tall * Edge, box.pixel, palette.canvas.toArgb(), box.strength)
        pen.fill(mesh, box.pixel, ink(port.color, box), wide * 2)
    }

    private fun socket(mesh: SurfaceGraphMesh, x: Float, y: Float, port: BlueprintPinLook, box: SculptBox) {
        circle(x, y, tall, box)
        pen.fill(mesh, box.pixel, palette.canvas.toArgb(), tall * 2)
        val band = tall * Band
        circle(x, y, tall - band / 2, box)
        pen.outline(mesh, band / 2, box.pixel, port.color.toArgb(), box.strength)
    }

    private fun circle(x: Float, y: Float, radius: Float, box: SculptBox) =
        pen.roundRect(x - radius, y - radius, x + radius, y + radius, radius, box.pixel / 5)

    private fun strip(mesh: SurfaceGraphMesh, strip: PortStrip, box: SculptBox, onRight: Boolean, grown: Float) {
        val width = box.length(GraphPresentation.StripWidth.toFloat(), GraphPresentation.StripFloor.toFloat()) * grown
        val left = if (onRight) box.right - width else box.left
        val top = box.top + strip.top.toFloat() * box.zoom
        val bottom = box.top + strip.bottom.toFloat() * box.zoom
        pen.roundRect(left, top, left + width, bottom, 0f, box.pixel)
        pen.fill(mesh, box.pixel, ink(strip.color, box), minOf(width, bottom - top))
    }

    private fun ink(color: Color, box: SculptBox): Int = color.copy(alpha = color.alpha * box.strength).toArgb()

    private inline fun eachPort(card: Card, look: BlueprintCardLook, draw: (Pin, BlueprintPinLook) -> Unit) {
        for (at in card.pins.indices) {
            val port = look.pins.getOrNull(at) ?: continue
            if (port.connected) draw(card.pins[at], port)
        }
    }

    private companion object {
        const val Edge = 0.17f
        const val Band = 0.36f
        const val Grown = 1.25f
        const val GrownStrip = 2f
    }
}
