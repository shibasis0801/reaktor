package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintRim
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.StrokePattern
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CardRimTest {
    @Test
    fun everyStateHasAPatternOfItsOwnNextToItsColour() {
        assertEquals(1, runs(BlueprintRim(Color.Green)).size, "A whole rim has no gap")
        assertTrue(runs(BlueprintRim(Color.Green, StrokePattern.Dashed)).size >= 6)
        val open = runs(BlueprintRim(Color.Green, open = true))
        assertEquals(2, open.size, "An open rim is broken once at the top")
        assertEquals(open[0].count(), open[1].count(), absoluteTolerance = 2)
    }

    /** Stretches of the rim's colour along the top edge of its card. */
    private fun runs(rim: BlueprintRim): List<IntRange> {
        var found = emptyList<IntRange>()
        SizeOnlyRig(OneCard(rim)).run { rig ->
            rig.look("card", 46.0, 1.0)
            val pixels = rig.pixels()
            val at = rig.state.viewport()
            val left = (at.x + 40.0 + Corner).roundToInt()
            val lit = (0 until 272 - Corner * 2).filter { x ->
                (-2..2).map { pixels[left + x, (at.y + 80.0).roundToInt() + it] }.any { it.green > .6f && it.red < .4f }
            }
            found = lit.fold(emptyList()) { runs, x ->
                val last = runs.lastOrNull()?.takeIf { it.last == x - 1 }
                if (last == null) runs.plusElement(x..x) else runs.dropLast(1).plusElement(last.first..x)
            }
        }
        return found
    }

    private fun assertEquals(one: Int, other: Int, absoluteTolerance: Int) =
        assertTrue(one - other in -absoluteTolerance..absoluteTolerance, "$one against $other")

    private class OneCard(rim: BlueprintRim) : RigGraph {
        private val card = Card("card", 40.0, 80.0, 272.0, 92.0, emptyList(), 0)
        override val nodes = listOf(SurfaceGraphNode("card", "Card", "", "area", Color.Gray, rim = rim))
        override val links = emptyList<SurfaceGraphLink>()
        override val groups = listOf(SurfaceGraphGroup("area", "Area"))
        override val layout = BlueprintLayout(
            "one", mapOf("card" to card),
            listOf(Frame("area", "Area", 0.0, 0.0, 360.0, 220.0, setOf("card"), emptyList(), false)),
            emptyList(),
            360.0,
            220.0,
        )
    }

    private companion object {
        const val Corner = 12
    }
}
