package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintPlate
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RestingWiresTest {
    @Test
    fun wiresSideBySideNeverAddUpToABoldLine() {
        val bare = picture(wires = 0)
        assertTrue(boldest(bare, picture(wires = 1)) > 0f, "One wire can be seen from afar")
        val bundle = boldest(bare, picture(wires = 40))
        assertTrue(bundle <= SurfaceGraphWiring.Whisper.resting + Rounding, "$bundle")
    }

    @Test
    fun aWireInABundleStillTellsItsOwnStrength() = SizeOnlyRig(Bundle(40)).run { rig ->
        rig.look(Bundle.West, BlueprintPlate.Height / 2, Afar)
        val strengths = rig.state.painted()!!.wires.map { it.strength }
        assertEquals(List(40) { SurfaceGraphWiring.Whisper.resting }, strengths)
    }

    private fun picture(wires: Int): PixelMap {
        lateinit var picture: PixelMap
        SizeOnlyRig(Bundle(wires)).run { rig ->
            rig.look(Bundle.West, BlueprintPlate.Height / 2, Afar)
            picture = rig.pixels()
        }
        return picture
    }

    /** The highest opacity that white wires reach between the two cards, over the same picture without them. */
    private fun boldest(bare: PixelMap, wired: PixelMap): Float {
        val across = bare.width / 2 + 40..bare.width / 2 + 100
        return across.maxOf { x ->
            (0 until bare.height).maxOf { y -> (wired[x, y].red - bare[x, y].red) / (1f - bare[x, y].red) }
        }
    }

    /** Two cards far apart. Their [wires] run side by side, closer together than a pixel when seen from afar. */
    private class Bundle(wires: Int) : RigGraph {
        override val nodes = listOf(West, East).map { SurfaceGraphNode(it, it, "", "area", Color.Cyan) }
        override val links = List(wires) { SurfaceGraphLink("wire$it", West, East, color = Color.White) }
        override val groups = listOf(SurfaceGraphGroup("area", "Area"))
        override val reading = PlateGraph.Reading
        override val layout: BlueprintLayout<String> = place()

        private fun place(): BlueprintLayout<String> {
            val west = Card(West, 100.0, 200.0, BlueprintPlate.Width, BlueprintPlate.Height, emptyList(), 0)
            val east = west.copy(id = East, x = 4000.0)
            val lanes = links.mapIndexed { at, link ->
                val y = west.y + at * Lane
                Link(
                    id = link.id,
                    from = West,
                    to = East,
                    fromPort = null,
                    toPort = null,
                    kind = LinkKind.Wire,
                    members = listOf(link.id),
                    points = listOf(west.x + west.width to y, east.x to y),
                )
            }
            val area = Frame("area", "Area", 0.0, 0.0, 4500.0, 600.0, setOf(West, East), emptyList(), false)
            return BlueprintLayout("bundle", listOf(west, east).associateBy { it.id }, listOf(area), lanes, 4500.0, 600.0)
        }

        companion object {
            const val West = "west"
            const val East = "east"
            const val Lane = 5.0
        }
    }

    private companion object {
        const val Afar = .08
        const val Rounding = .02f
    }
}
