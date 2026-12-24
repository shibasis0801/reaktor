package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AreaNameTest {
    @Test
    fun aDockedNameLiesAboveTheCardsOfItsOwnArea() = listOf(.25, .4, .5).forEach { zoom ->
        SizeOnlyRig(TrackGraph(), size = IntSize(1440, 900)).run { rig ->
            rig.look("Prepare the talk-2", 0.0, zoom)
            val frame = assertNotNull(rig.state.painted())
            for (area in frame.areas) {
                val name = assertNotNull(area.name, "$zoom: ${area.key}")
                assertTrue(area.box.contains(name), "$zoom: $area")
                assertTrue(frame.cards.none { it.box.overlaps(name) }, "$zoom: $area")
            }
        }
    }

    @Test
    fun nearByTheHeaderNamesTheAreaAndShowsHowFarItIs() {
        val filled = listOf(0f, .5f, 1f).map { share ->
            var lit = 0
            SizeOnlyRig(TrackGraph(progress = share), size = IntSize(1440, 900)).run { rig ->
                rig.look("Prepare the talk-2", 0.0, .9)
                val area = rig.state.painted()!!.areas.first { it.key == "Prepare the talk" }
                assertEquals(null, area.name, "The header names the area")
                lit = rig.pixels().greenIn(area.box.copy(top = area.box.top + 6f, bottom = area.box.top + 30f))
            }
            lit
        }
        val whole = filled[2] - filled[0]
        assertTrue(whole > 200, "$filled")
        assertTrue((filled[1] - filled[0]) in whole / 3..whole * 2 / 3, "$filled")
    }

    @Test
    fun aNarrowAreaKeepsItsNameToItself() {
        val names = listOf("Economics", "Neuroscience")
        val graph = PlateGraph(columns = 1, names = names, reading = PlateGraph.Reading)
        SizeOnlyRig(graph, size = IntSize(390, 844)).run { rig ->
            rig.look(PlateGraph.id(names[0], 0), 0.0, .15)
            val areas = rig.state.painted()!!.areas
            assertEquals(names, areas.map { it.key })
            for (area in areas) {
                val name = assertNotNull(area.name, area.key)
                assertTrue(areas.none { it.key != area.key && it.box.overlaps(name) }, "$area")
            }
        }
    }

    private fun Rect.contains(inner: Rect) =
        inner.left >= left && inner.right <= right && inner.top >= top && inner.bottom <= bottom

    private fun PixelMap.greenIn(box: Rect): Int {
        var found = 0
        for (x in box.left.roundToInt().coerceAtLeast(0) until box.right.roundToInt().coerceAtMost(width)) {
            for (y in box.top.roundToInt().coerceAtLeast(0) until box.bottom.roundToInt().coerceAtMost(height)) {
                val pixel = this[x, y]
                if (pixel.green > .7f && pixel.red < .35f && pixel.blue < .35f) found++
            }
        }
        return found
    }
}
