package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Pin

/** A length of a card's edge that stands for the ports beside it. [top] and [bottom] count from the card's top. */
internal class PortStrip(val pins: List<Pin>, val color: Color, val top: Double, val bottom: Double)

/**
 * The strips along one edge of a card too small for whole ports. The edge is split halfway between ports, so every
 * port lies on its own strip and its wires end there. Neighbours of one colour share a strip.
 */
internal fun portStrips(card: Card, look: BlueprintCardLook, provides: Boolean): List<PortStrip> {
    val runs = portRuns(card, look, provides)
    val inset = minOf(SculptSpec.Radius.toDouble(), card.height / 4)
    return runs.mapIndexed { index, run ->
        val above = runs.getOrNull(index - 1)?.let { halfway(it.pins.last(), run.pins.first()) }
        val below = runs.getOrNull(index + 1)?.let { halfway(run.pins.last(), it.pins.first()) }
        PortStrip(run.pins, run.color, above ?: inset, below ?: (card.height - inset))
    }
}

private class PortRun(val color: Color) {
    val pins = ArrayList<Pin>()
}

private fun portRuns(card: Card, look: BlueprintCardLook, provides: Boolean): List<PortRun> {
    val runs = ArrayList<PortRun>()
    card.pins.zip(look.pins)
        .filter { (pin, port) -> pin.provides == provides && port?.connected == true }
        .sortedBy { (pin, _) -> pin.y }
        .forEach { (pin, port) ->
            val color = port?.color ?: return@forEach
            if (runs.lastOrNull()?.color != color) runs += PortRun(color)
            runs.last().pins += pin
        }
    return runs
}

private fun halfway(upper: Pin, lower: Pin): Double = (upper.y + lower.y) / 2
