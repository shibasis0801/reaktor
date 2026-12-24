package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import dev.shibasis.reaktor.blueprint.BlueprintPlate
import dev.shibasis.reaktor.blueprint.BlueprintTier
import dev.shibasis.reaktor.blueprint.canvas.PaintedFrame
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReadingTiersTest {
    @Test
    fun aMapSeenFromAfarNamesItsLandmarksInFullAndNeverOverEachOther() = map().run { rig ->
        rig.look(PlateGraph.id("Foundations", 5), 100.0, .2)
        val frame = rig.painted()
        assertEquals(BlueprintTier.Overview, frame.presentation.tier)
        assertTrue(frame.titles.size >= 4, "${frame.titles}")
        val whole = rig.graph.nodes.filter { it.plate!!.prominence > 0 }.associate { it.id to it.title }
        for (label in frame.titles) {
            assertEquals(whole[label.card], label.text)
            assertTrue(label.size >= 11.0)
        }
        assertApart(frame.titles.map { it.box })
        assertEquals(emptyList(), frame.ports, "Ports would only be specks here")
    }

    @Test
    fun aDraggedMapKeepsTheNamesItHas() = map().run { rig ->
        rig.look(PlateGraph.id("Foundations", 5), 100.0, .18)
        val before = rig.painted().names()
        assertTrue(before.isNotEmpty())
        val at = rig.state.viewport()
        rig.state.restore(at.x + 37, at.y - 21, at.zoom)
        rig.frames()
        assertEquals(before, rig.painted().names())
    }

    @Test
    fun fromTheMiddleDistanceEveryCardIsAPlateWithItsOwnTitle() = listOf(.3, .4, .6).forEach { zoom ->
        map().run { rig ->
            rig.look(PlateGraph.id("Foundations", 5), 116.0, zoom)
            val frame = rig.painted()
            assertEquals(BlueprintTier.Middle, frame.presentation.tier, "$zoom")
            val boxes = frame.cards.associate { it.id to it.box }
            assertEquals(boxes.keys, frame.titles.map { it.card }.toSet(), "$zoom")
            for (title in frame.titles) {
                val card = boxes.getValue(title.card)
                assertTrue(title.size >= 11.0 && title.box.isIn(card), "$zoom: $title in $card")
            }
        }
    }

    @Test
    fun nearByAPressOnARowMeansThatRow() = map(open = PlateGraph.id("Foundations", 1)).run { rig ->
        val open = PlateGraph.id("Foundations", 1)
        rig.look(open, BlueprintPlate.rowMiddle(7), 1.0)
        assertEquals(BlueprintTier.Detail, rig.painted().presentation.tier)
        rig.click(open, 176.0, BlueprintPlate.rowMiddle(9))
        assertEquals("$open#9", rig.selected.value)
        val closed = PlateGraph.id("Foundations", 5)
        rig.look(closed, 116.0, 1.0)
        rig.click(closed, 176.0, BlueprintPlate.rowMiddle(1))
        assertEquals("$closed#1", rig.selected.value, "A closed card lists its first rows")
        rig.click(closed, 176.0, 20.0)
        assertEquals(closed, rig.selected.value)
    }

    @Test
    fun aRowThatIsNotDrawnCannotBePressed() = listOf(.2, .4).forEach { zoom ->
        map().run { rig ->
            val card = PlateGraph.id("Foundations", 6)
            rig.look(card, 116.0, zoom)
            rig.click(card, 176.0, BlueprintPlate.rowMiddle(1))
            assertEquals(card, rig.selected.value, "$zoom")
        }
    }

    @Test
    fun namesOfAreasStayInsideTheirOwnFrames() = listOf(IntSize(1440, 900), IntSize(390, 844)).forEach { size ->
        for (zoom in listOf(.1, .2, .4, 1.0)) map(size = size).run { rig ->
            rig.look(PlateGraph.id("Foundations", 1), 0.0, zoom)
            val areas = rig.painted().areas.filter { it.name != null }
            assertTrue(areas.isNotEmpty(), "$size at $zoom")
            for (area in areas) {
                val name = area.name!!
                assertTrue(name.top >= area.box.top && name.left >= area.box.left, "$size at $zoom: $area")
                val others = rig.painted().areas.filter { it.key != area.key }
                assertTrue(others.none { it.box.overlaps(name) }, "$size at $zoom: $area")
            }
            assertEquals(1, areas.map { it.name!!.height }.toSet().size, "Areas of one row are named in one size")
        }
    }

    @Test
    fun theNameOfAnAreaStaysInViewWhileItsTopDoesNot() = map().run { rig ->
        rig.look(PlateGraph.id("Foundations", 13), 200.0, .8)
        val area = rig.painted().areas.single { it.key == "Foundations" }
        assertTrue(area.box.top < 0f)
        val name = assertNotNull(area.name)
        assertTrue(name.top >= rig.state.insetTop && name.bottom < 120f, "$name")
    }

    @Test
    fun aRestingWireWhispersAndALitOneShowsItsWay() = map().run { rig ->
        rig.look(PlateGraph.id("Foundations", 3), 116.0, .4)
        assertTrue(rig.painted().wires.single().strength in .08f..0.12f)
        val lights = mapOf("Foundations" to PlateGraph.Light.leaving, "Systems" to PlateGraph.Light.arriving)
        for ((chosen, color) in lights) {
            rig.selected.value = PlateGraph.id(chosen, 0)
            rig.frames()
            val wire = rig.painted().wires.single()
            assertEquals(color, wire.color, chosen)
            assertTrue(wire.strength >= .9f, chosen)
        }
        rig.selected.value = PlateGraph.id("Systems", 6)
        rig.frames()
        assertTrue(rig.painted().wires.single().strength < .08f, "A wire that is not asked for steps back")
    }

    private fun map(open: String? = null, size: IntSize = IntSize(1440, 900)) =
        SizeOnlyRig(PlateGraph(open = open), size = size)

    private suspend fun SizeOnlyRig.painted(): PaintedFrame {
        frames()
        return assertNotNull(state.painted())
    }

    /** Where every name lies on the map itself, whatever part of it is in view. */
    private fun PaintedFrame.names(): Map<String, Pair<Int, Int>> = titles.associate {
        it.card to ((it.box.left - camera.x).roundToInt() to (it.box.top - camera.y).roundToInt())
    }

    private fun assertApart(boxes: List<Rect>) = boxes.forEachIndexed { at, box ->
        for (other in boxes.drop(at + 1)) assertFalse(box.overlaps(other), "$box over $other")
    }

    private fun Rect.isIn(outer: Rect) =
        left >= outer.left && top >= outer.top && right <= outer.right + 1f && bottom <= outer.bottom + 1f
}
