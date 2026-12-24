package dev.shibasis.reaktor.blueprint.canvas

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphPresentationTest {
    private val zooms = listOf(.05, .20, .45, 1.0, 1.5)

    @Test
    fun aSizeOnlyMapHasOneLevelAtEveryZoom() {
        assertEquals(setOf(GraphPresentation.Detail), zooms.map { GraphPresentation.whole(it).level }.toSet())
        assertTrue(zooms.all { GraphPresentation.whole(it).detailed })
    }

    @Test
    fun titlesNeverFallBelowElevenPixelsAndNeverShrinkOnTheWayIn() {
        val drawn = zooms.map { GraphPresentation.whole(it).title(13.0) * it }
        assertTrue(drawn.all { it >= GraphPresentation.TextFloor - 1e-9 }, "$drawn")
        assertEquals(drawn.sorted(), drawn)
        assertEquals(13.0, drawn[3])
    }

    @Test
    fun secondaryTextFadesByItsOwnSizeOnScreen() {
        fun strength(zoom: Double) = GraphPresentation.whole(zoom).secondary(11.0)
        assertEquals(0f, strength(7.0 / 11))
        assertEquals(1f, strength(9.0 / 11))
        assertTrue(strength(8.0 / 11) in .49f..0.51f)
    }

    @Test
    fun portsStayAtLeastEightPixelsWhileTheirCardIsSeventyWide() {
        val width = 272.0
        for (zoom in generateSequence(.02) { it + .01 }.takeWhile { it <= 2.0 }) {
            val shown = GraphPresentation.whole(zoom)
            if (!shown.ports(width)) continue
            assertTrue(shown.portHeight * zoom >= GraphPresentation.PortFloor - 1e-9, "$zoom")
        }
        assertFalse(GraphPresentation.whole(.25).ports(width))
        assertTrue(GraphPresentation.whole(.26).ports(width))
    }

    @Test
    fun aPressReachesTheSameDistanceOnScreenAtEveryZoom() {
        for (zoom in zooms) {
            val shown = GraphPresentation.whole(zoom)
            assertEquals(14.0, shown.portReach(touch = false) * zoom, 1e-9)
            assertEquals(22.0, shown.portReach(touch = true) * zoom, 1e-9)
        }
    }
}
