package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintPinLook
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.graph.core.PortWiring
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PortStripsTest {
    @Test
    fun oneColourTakesTheWholeEdgeBetweenTheCorners() {
        val strip = strips(Port("a", 30.0), Port("b", 60.0)).single()
        assertEquals(listOf("a", "b"), strip.pins.map { it.key })
        assertEquals(10.0 to 82.0, strip.top to strip.bottom)
    }

    @Test
    fun coloursMeetHalfwayBetweenTheirPorts() {
        val (upper, lower) = strips(Port("low", 70.0, Color.Red), Port("high", 20.0))
        assertEquals("high" to "low", upper.pins.single().key to lower.pins.single().key)
        assertEquals(45.0 to 45.0, upper.bottom to lower.top)
    }

    @Test
    fun everyPortLiesOnItsOwnStrip() {
        val colours = listOf(Color.Cyan, Color.Red, Color.Red, Color.Cyan, Color.Green)
        val ports = colours.mapIndexed { at, colour -> Port("p$at", 12.0 + at * 17, colour) }
        val strips = strips(*ports.toTypedArray())
        assertEquals(listOf(1, 2, 1, 1), strips.map { it.pins.size })
        assertTrue(strips.all { strip -> strip.pins.all { it.y in strip.top..strip.bottom } })
        assertTrue(strips.zipWithNext().all { (upper, lower) -> upper.bottom == lower.top })
    }

    @Test
    fun aStripHoldsOnlyConnectedPortsOfItsSide() {
        val ports = arrayOf(Port("in", 30.0), Port("out", 30.0, provides = true), Port("idle", 60.0, connected = false))
        assertEquals(listOf("in"), strips(*ports).flatMap { it.pins }.map { it.key })
        assertEquals(listOf("out"), strips(*ports, provides = true).flatMap { it.pins }.map { it.key })
        assertTrue(strips(Port("idle", 60.0, connected = false)).isEmpty())
    }

    private class Port(
        val key: String,
        val y: Double,
        val color: Color = Color.Cyan,
        val provides: Boolean = false,
        val connected: Boolean = true,
    )

    private fun strips(vararg ports: Port, provides: Boolean = false): List<PortStrip> {
        val pins = ports.map { Pin(it.key, "relation", it.provides, it.y, PortWiring.Connected) }
        val looks = ports.map { BlueprintPinLook(it.color, "", Color.White, filled = true, connected = it.connected) }
        val card = Card("card", 0.0, 0.0, 272.0, 92.0, pins, 0)
        return portStrips(card, BlueprintCardLook(Color.Cyan, null, "Card", "", pins = looks), provides)
    }
}
