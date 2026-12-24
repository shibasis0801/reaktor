package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.ui.unit.IntSize
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.Card
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GraphMarkerCapTest {
    @Test
    fun excludesCardsSmallerThanTwentyFourCssPixels() {
        val boxes = List(40) { i ->
            Card("c-$i", (i % 10) * 120.0, (i / 10) * 80.0, 100.0, 60.0, emptyList(), 0)
        }
        val tinyZoom = Viewport(0.0, 0.0, zoom = 0.2)
        val tinyResult = selectVisibleMarkers(boxes, tinyZoom, IntSize(1200, 800), density = 1f)
        assertTrue(tinyResult.isEmpty(), "Cards rendered at 20x12 CSS px must not spawn markers")

        val readableZoom = Viewport(0.0, 0.0, zoom = 0.5)
        val readableResult = selectVisibleMarkers(boxes, readableZoom, IntSize(1200, 800), density = 1f)
        assertEquals(40, readableResult.size)
    }

    @Test
    fun capsVisibleMarkersStrictlyAtTwoHundredFiftySixWithPriorityRetained() {
        val boxes = List(600) { i ->
            Card("c-$i", (i % 30) * 60.0, (i / 30) * 60.0, 48.0, 48.0, emptyList(), 0)
        }
        val view = Viewport(0.0, 0.0, zoom = 1.0)
        val selected = selectVisibleMarkers(
            boxes = boxes,
            view = view,
            canvas = IntSize(2000, 1600),
            density = 1f,
            priorityIndices = setOf(599),
        )
        assertEquals(MaxVisibleMarkers, selected.size)
        assertTrue(599 in selected, "Priority selected card must be retained inside 256 marker cap")
    }
}
