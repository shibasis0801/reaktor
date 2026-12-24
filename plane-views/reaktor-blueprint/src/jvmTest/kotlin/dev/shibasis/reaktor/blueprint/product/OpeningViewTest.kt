package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpeningViewTest {
    private val framing = SurfaceGraphFraming(share = .7, least = .85, most = 1.4)

    @Test
    fun aMapKeepsNoRoomForABarThatIsNotThere() = assertEquals(12.0, SurfaceGraphExplorerState().insetTop)

    @Test
    fun aSmallSceneFillsItsShareOfTheView() = opened(cards = 3, tracks = 1) { rig ->
        val zoom = rig.state.zoom
        assertTrue(zoom in framing.least..framing.most, "$zoom")
        val share = max(rig.layout.width * zoom / 1440, rig.layout.height * zoom / 900)
        assertTrue(zoom == framing.most || share in .6..0.75, "$share of the view at $zoom")
    }

    @Test
    fun aLargeSceneOpensReadableWhereReadingStarts() = opened(cards = 20, tracks = 9) { rig ->
        assertEquals(framing.least, rig.state.zoom, 1e-3)
        val first = rig.state.painted()!!.areas.first().box
        assertTrue(first.left in 0f..90f && first.top in 0f..90f, "$first")
    }

    private fun opened(cards: Int, tracks: Int, check: (SizeOnlyRig) -> Unit) {
        val graph = TrackGraph(cards, List(tracks) { "Track $it" }, reading = SurfaceGraphReading(framing = framing))
        SizeOnlyRig(graph, size = IntSize(1440, 900)).run { rig ->
            rig.frames()
            check(rig)
        }
    }
}
