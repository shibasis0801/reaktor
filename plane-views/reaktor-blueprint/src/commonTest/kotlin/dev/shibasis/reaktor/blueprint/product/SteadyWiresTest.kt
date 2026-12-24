package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.LinkPart
import dev.shibasis.reaktor.blueprint.PinRef
import dev.shibasis.reaktor.blueprint.canvas.WireLight
import dev.shibasis.reaktor.blueprint.canvas.WireStrength
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SteadyWiresTest {
    private val nodes = listOf("a", "b", "c", "d").map { SurfaceGraphNode(it, "Card $it", "") }

    /** Two wires from left to right that share a trunk. */
    private val wires = listOf(wire("one", "a", "c"), wire("two", "b", "d"))
    private val trunk = piece("shared", "left", "right", LinkPart.Trunk, listOf("one", "two"))

    @Test
    fun aCutWireNamesTheCardItWouldReachWhateverItsPiecesAreCalled() {
        val start = piece("x", "a", "c", LinkPart.CutStart, listOf("one"))
        val end = piece("y", "a", "c", LinkPart.CutEnd, listOf("one"))
        for (links in listOf(listOf(start, end), listOf(end, start), listOf(end))) {
            assertEquals("Card a", steady(links).label(end))
        }
        assertEquals("Card c", steady(listOf(start)).label(start))
    }

    @Test
    fun aTrunkStaysLitWhileThePiecesOfItsWiresAreNotLoaded() {
        fun strength(focus: WireFocus) = steady(listOf(trunk), focus).style(trunk).alpha
        assertEquals(WireStrength.Trunk, strength(WireFocus(null, null, emptySet())))
        assertEquals(WireStrength.Focused, strength(WireFocus("a", null, emptySet())))
        assertEquals(WireStrength.Focused, strength(WireFocus(null, PinRef("d", "in", false), emptySet())))
        assertEquals(WireStrength.Quiet, strength(WireFocus(null, PinRef("d", "in", true), emptySet())))
        assertEquals(WireStrength.Focused, strength(WireFocus(null, null, setOf("b", "d"))))
        assertEquals(WireStrength.Quiet, strength(WireFocus(null, null, setOf("a", "d"))))
    }

    @Test
    fun aWireKnowsItsEndsInAnyOrderOfPieces() {
        val pieces = listOf(LinkPart.Arrival, LinkPart.Departure).map { piece(it.name, "a", "c", it, listOf("one")) }
        for (links in listOf(pieces + trunk, listOf(trunk) + pieces.reversed())) {
            val parts = WireParts(links)
            val leaving = links.indexOfFirst { it.part.leaves }
            val arriving = links.indexOfFirst { it.part.arrives }
            for (at in listOf(leaving, arriving)) assertEquals(leaving to arriving, parts.head(at) to parts.tail(at))
            assertEquals(links.indices.toSet(), parts.whole(listOf(arriving)).toSet())
        }
        assertEquals(0 to 0, WireParts(pieces.take(1)).let { it.head(0) to it.tail(0) })
    }

    @Test
    fun aLitWireTakesTheColourOfTheWayItRunsAndPointsWhereItArrives() {
        val light = WireLight(arriving = Color.Blue, leaving = Color.Green, head = 9f)
        val pieces = listOf(LinkPart.Departure, LinkPart.Arrival).map { piece(it.name, "a", "c", it, listOf("one")) }
        val lit = listOf(wire("one", "a", "c").copy(light = light, color = Color.Gray))
        fun styles(focus: WireFocus) = steady(pieces, focus, lit).let { wires -> pieces.map(wires::style) }

        assertEquals(listOf(Color.Green, Color.Green), styles(WireFocus("a", null, emptySet())).map { it.color })
        assertEquals(listOf(Color.Blue, Color.Blue), styles(WireFocus("c", null, emptySet())).map { it.color })
        assertEquals(listOf(Color.Blue), styles(WireFocus(null, PinRef("c", "in", false), emptySet())).map { it.color }.distinct())
        assertEquals(listOf(Color.Gray), styles(WireFocus("b", null, emptySet())).map { it.color }.distinct())
        assertEquals(listOf(0f, 9f), styles(WireFocus("a", null, emptySet())).map { it.head })
        assertEquals(listOf(0f, 0f), styles(WireFocus(null, null, emptySet())).map { it.head })
    }

    @Test
    fun whisperingWiresAreAFaintGrainWithoutWordsUntilOneIsInFocus() {
        val whole = piece("one", "a", "c", LinkPart.Whole, listOf("one"))
        val links = listOf(whole, trunk)
        fun styles(item: String?) = steady(links, WireFocus(item, null, emptySet()), wiring = SurfaceGraphWiring.Whisper)
        val rest = styles(null)
        for (link in links) {
            assertTrue(rest.style(link).alpha in .08f..0.12f, "$link")
            assertFalse(rest.style(link).cased, "A strip of canvas would show more than the wire")
        }
        assertNull(rest.label(trunk), "A bundle does not count its wires aloud")
        assertTrue(styles("a").style(whole).alpha >= .9f)
        assertTrue(styles("b").style(whole).alpha < rest.style(whole).alpha)
        assertEquals("2", steady(links).label(trunk), "Other maps keep their counts")
    }

    @Test
    fun aLayerThatIsOffComesOutForItsOwnPortsOnly() {
        val whole = piece("one", "a", "c", LinkPart.Whole, listOf("one"))
        fun strength(focus: WireFocus) = steady(listOf(whole), focus, shows = { false }).style(whole).alpha
        assertEquals(0f, strength(WireFocus(null, null, emptySet())))
        assertEquals(0f, strength(WireFocus("a", null, emptySet())))
        assertEquals(WireStrength.Focused, strength(WireFocus("a", PinRef("a", "out", true), emptySet())))
    }

    @Test
    fun aWireKeepsItsOwnArrowheadWeightAndSwitchInAndOutOfFocus() {
        val whole = piece("one", "a", "c", LinkPart.Whole, listOf("one"))
        val own = listOf(wire("one", "a", "c").copy(head = 7f, weight = .5f, open = true))
        for (item in listOf(null, "a")) {
            val style = steady(listOf(whole), WireFocus(item, null, emptySet()), own).style(whole)
            assertEquals(7f, style.head)
            assertTrue(style.open)
        }
        assertEquals(WireStrength.Resting / 2, steady(listOf(whole), wires = own).style(whole).alpha)
        assertEquals(WireStrength.Focused, steady(listOf(whole), WireFocus("a", null, emptySet()), own).style(whole).alpha)
    }

    private fun steady(
        links: List<Link>,
        focus: WireFocus = WireFocus(null, null, emptySet()),
        wires: List<SurfaceGraphLink> = this.wires,
        wiring: SurfaceGraphWiring = SurfaceGraphWiring.Standard,
        shows: (Link) -> Boolean = { true },
    ): SteadyWires {
        val layout = BlueprintLayout("steady", emptyMap(), emptyList(), links, 100.0, 100.0)
        val items = SurfaceGraphExplorerPresentation(layout, nodes, wires, emptyList())
        return SteadyWires(items, focus, Color.White, wiring, shows)
    }

    private fun wire(id: String, from: String, to: String) =
        SurfaceGraphLink(id, from, to, fromPort = "out", toPort = "in")

    private fun piece(id: String, from: String, to: String, part: LinkPart, members: List<String>) =
        Link(id, from, to, "out", "in", LinkKind.Wire, members, listOf(0.0 to 0.0, 50.0 to 0.0), part = part)
}
