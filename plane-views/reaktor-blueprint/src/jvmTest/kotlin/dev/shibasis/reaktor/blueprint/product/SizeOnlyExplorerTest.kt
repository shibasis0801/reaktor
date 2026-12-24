package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.IntSize
import dev.shibasis.reaktor.blueprint.PinRef
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import dev.shibasis.reaktor.blueprint.canvas.PaintedPort
import dev.shibasis.reaktor.blueprint.canvas.WireStrength
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SizeOnlyExplorerTest {
    private val zooms = listOf(.05, .20, .45, 1.0, 1.5)

    @Test
    fun aPressOnACardMeansTheSameAtEveryZoom() = zooms.forEach { zoom ->
        chain().run { rig ->
            rig.look("b", 46.0, zoom)
            rig.click("b", 136.0, 46.0)
            assertEquals("b", rig.selected.value, "$zoom")
            assertNull(rig.state.port)
        }
    }

    @Test
    fun levelsPortsAndWiresDoNotDependOnZoomOrDensity() = listOf(1f, 2f, 3f).forEach { density ->
        chain(density).run { rig ->
            for (zoom in zooms) {
                rig.look("b", 46.0, zoom)
                val shown = rig.state.presentation!!
                assertEquals(GraphPresentation.whole(shown.zoom), shown)
                assertEquals(zoom, shown.zoom, 1e-3)
                assertEquals(rig.layout.cards.values.toList(), rig.state.cards)
            }
        }
    }

    @Test
    fun aPortAnswersWhereItIsDrawnAndLightsOnlyItsWires() = listOf(1f, 2f, 3f).forEach { density ->
        for (zoom in listOf(.27, .45, 1.0, 1.5)) chain(density).run { rig ->
            rig.look("b", 46.0, zoom)
            val near = 13.0 / zoom
            rig.click("b", 272.0 + near, 55.0)
            assertEquals(PinRef("b", "next:out", true), rig.state.port, "$density at $zoom")
            rig.click("b", 0.0 - near, 19.0)
            assertEquals(PinRef("b", "first:in", false), rig.state.port, "$density at $zoom")
        }
    }

    @Test
    fun theStripsOfASmallCardAnswerLikeItsPorts() = listOf(.05, .1, .2).forEach { zoom ->
        chain().run { rig ->
            rig.look("b", 46.0, zoom)
            for (pixels in listOf(-1.0, 2.0)) {
                rig.click("b", 272.0 + pixels / zoom, 55.0)
                assertEquals(PinRef("b", "next:out", true), rig.state.port, "$pixels px past the right edge at $zoom")
                rig.click("b", 0.0 - pixels / zoom, 19.0)
                assertEquals(PinRef("b", "first:in", false), rig.state.port, "$pixels px past the left edge at $zoom")
            }
            rig.click("b", 136.0, 46.0)
            assertNull(rig.state.port, "The face of the card is the card at $zoom")
        }
    }

    @Test
    fun thePaintedFrameHoldsTheSameGraphAtEveryZoom() = listOf(1f, 2f).forEach { density ->
        chain(density).run { rig ->
            rig.selected.value = "b"
            for (zoom in zooms) {
                rig.look("b", 46.0, zoom)
                val frame = rig.state.painted()!!
                assertEquals(setOf("first", "next"), frame.wires.flatMap { it.members }.toSet(), "$zoom")
                assertTrue(frame.cards.any { it.id == "b" }, "$zoom")
                val title = frame.titles.single { it.card == "b" }
                assertTrue(title.size >= 11.0 && title.strength > 0f && title.box.width > 0f, "$zoom: $title")
                val ports = frame.ports.filter { it.card == "b" }
                val keys = ports.map { it.key to it.provides }.toSet()
                assertEquals(setOf("first:in" to false, "next:out" to true), keys, "$zoom")
                ports.forEach { assertDrawnWhereWiresEnd(it, small = zoom * 272 < 70) }
            }
        }
    }

    @Test
    fun aWireOutOfViewIsReportedWithTheStrengthItHasNow() = chain().run { rig ->
        rig.selected.value = "c"
        rig.look("c", 46.0, 4.0)
        assertEquals(WireStrength.Focused, rig.strength("next"))
        rig.look("a", 46.0, 4.0)
        rig.selected.value = "a"
        rig.frames()
        assertEquals(WireStrength.Focused, rig.strength("first"))
        assertEquals(WireStrength.Quiet, rig.strength("next"))
    }

    @Test
    fun aFingerGetsALargerTargetThanAPointerWithinTheSameGraph() = listOf(1f, 2f).forEach { density ->
        chain(density).run { rig ->
            rig.look("b", 46.0, 1.0)
            rig.click("b", 290.0, 55.0)
            assertNull(rig.state.port, "A pointer reaches 14 px")
            assertEquals(14.0, rig.state.painted()!!.ports.first().reach, 1e-3)
        }
        chain(density).run { rig ->
            rig.look("b", 46.0, 1.0)
            rig.click("b", 290.0, 55.0, PointerType.Touch)
            delay(DoubleTapWait)
            rig.look("b", 46.0, 1.0)
            assertEquals(PinRef("b", "next:out", true), rig.state.port, "A finger reaches 22 px")
            assertEquals(22.0, rig.state.painted()!!.ports.first().reach, 1e-3)
        }
    }

    @Test
    fun everyCardOfAnOverviewGetsItsTitleWithinAFewFrames() {
        SizeOnlyRig(SizeOnlyGraph.overview(360, columns = 18), size = IntSize(1440, 900)).run { rig ->
            assertTrue(rig.state.zoom in .15.. .25, "${rig.state.zoom}")
            val frames = (1..TitleFrames).firstOrNull {
                rig.frames(1)
                rig.state.painted()!!.titles.size == 360
            }
            assertTrue(frames != null, "${rig.state.painted()!!.titles.size} of 360 titles after $TitleFrames frames")
            assertTrue(rig.state.painted()!!.titles.all { it.size == 11.0 && it.strength == 1f && it.box.width > 0f })
        }
    }

    @Test
    fun aMapOfTinyCardsNamesTheOneItWasCentredOn() {
        SizeOnlyRig(SizeOnlyGraph.overview(360, columns = 18), size = IntSize(600, 400)).run { rig ->
            assertTrue(rig.state.zoom * 272 < 38, "${rig.state.zoom}")
            assertEquals(emptyList(), rig.state.painted()!!.titles, "Nothing is looked at yet")
            rig.look("card187", 46.0, .08)
            delay(RestWait)
            rig.frames()
            val named = rig.state.painted()!!.titles.map { it.card to it.text }
            assertEquals(listOf("card187" to "Long title number 187"), named)
            rig.selected.value = "card190"
            rig.frames()
            assertEquals(listOf("card190"), rig.state.painted()!!.titles.map { it.card }, "The chosen card comes first")
        }
    }

    private fun chain(density: Float = 1f) = SizeOnlyRig(SizeOnlyGraph.chain(), density)

    private fun SizeOnlyRig.strength(wire: String): Float =
        state.painted()!!.wires.single { wire in it.members }.strength

    private fun assertDrawnWhereWiresEnd(port: PaintedPort, small: Boolean) {
        assertEquals(small, port.strip, "$port")
        if (small) {
            assertTrue(port.box.width >= 1.99f && port.box.height > port.box.width, "$port")
            assertTrue(port.box.inflate(.5f).contains(port.anchor), "$port")
        } else {
            assertTrue(port.box.width >= 7.99f && port.box.height >= 7.99f, "$port")
            assertTrue((port.box.center - port.anchor).getDistance() <= .5f, "$port")
        }
    }

    private companion object {
        const val DoubleTapWait = 450L

        /** Longer than a map counts as moving after its last move. */
        const val RestWait = 150L
        const val TitleFrames = 120
    }
}
