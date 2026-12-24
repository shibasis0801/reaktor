package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SurfaceGraphAreaChoiceTest {
    private val nodes = listOf(
        SurfaceGraphNode("task", "Task", "", rows = listOf(SurfaceGraphRow("step", "Step"))),
        SurfaceGraphNode("part", "Part", ""),
    )
    private val track = SurfaceGraphGroup("track", "Track", owner = "plan")
    private val component = SurfaceGraphGroup("component", "Component", owner = "part")
    private val shown = SurfaceGraphExplorerPresentation(
        BlueprintLayout("areas", emptyMap(), emptyList(), emptyList(), 1.0, 1.0),
        nodes,
        emptyList(),
        listOf(track, component),
    )

    @Test
    fun anAreaStandsForItsOwnerOnlyWhileThatHasNoCard() {
        assertTrue(shown.standsFor(track, "plan"))
        assertFalse(shown.standsFor(component, "part"), "The card shows that it was chosen")
        assertFalse(shown.standsFor(track, null))
        assertFalse(shown.standsFor(null, "plan"))
    }

    @Test
    fun choosingAWholeAreaPutsNothingAside() {
        assertFalse(shown.focuses("plan"))
        assertFalse(shown.focuses(null))
        assertEquals(listOf(true, true, true), listOf("task", "step", "part").map(shown::focuses))
    }

    @Test
    fun aPortWithNothingToCountStaysBlank() {
        fun tally(count: Int) = SurfaceGraphPort("port", true, count, Color.Cyan, "Leads on").tally
        assertEquals(listOf("", "1", "12"), listOf(0, 1, 12).map(::tally))
    }
}
