package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals

class AreaChoiceMountTest {
    @Test
    fun aPressOnTheHeaderOfAnAreaChoosesItsOwner() {
        val graph = TrackGraph()
        SizeOnlyRig(graph, size = IntSize(1440, 900)).run { rig ->
            rig.look("Prepare the talk-0", 0.0, .9)
            rig.click("Prepare the talk-0", 20.0, -74.0)
            assertEquals("Prepare the talk-plan", rig.selected.value)
        }
    }
}
