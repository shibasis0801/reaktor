package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintFootnote
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintPlate
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.canvas.GraphLevels
import dev.shibasis.reaktor.blueprint.canvas.WireLight
import dev.shibasis.reaktor.graph.core.PortWiring

/**
 * Two areas side by side on a map with reading tiers. Each holds [columns] by [rows] items, and the first item of
 * the second area needs the first item of the first one. Every third item is a landmark. [open] shows its rows.
 */
internal class PlateGraph(
    private val columns: Int = 4,
    private val rows: Int = 4,
    private val open: String? = null,
    private val names: List<String> = listOf("Foundations", "Systems"),
    override val reading: SurfaceGraphReading = Reading,
) : RigGraph {
    private val areaWidth = Margin * 2 + columns * BlueprintPlate.Width + (columns - 1) * Aisle

    override val groups = names.map { SurfaceGraphGroup(it, it, "${columns * rows} sources", Color.Cyan) }

    override val nodes = names.flatMap { area -> List(columns * rows) { node(area, it) } }

    override val links = listOf(
        SurfaceGraphLink(
            "needs", id(names[0], 0), id(names[1], 0), "Prerequisite", color = Color.Gray, light = Light,
            fromPort = "needs:out", toPort = "needs:in",
        ),
    )

    override val layout: BlueprintLayout<String> = place()

    private fun node(area: String, at: Int): SurfaceGraphNode {
        val id = id(area, at)
        val lessons = List(Lessons) { SurfaceGraphRow("$id#$it", "Lesson ${it + 1} of ${title(area, at)}") }
        return SurfaceGraphNode(
            id,
            title(area, at),
            "Book · A. Writer",
            area,
            Color.Cyan,
            rows = if (id == open) lessons else emptyList(),
            ports = ports(area, at),
            plate = SurfaceGraphPlate(
                prominence = if (at % 3 == 0) columns * rows - at else 0,
                footnotes = listOf(
                    BlueprintFootnote("← 1 prereq", Color.Blue),
                    BlueprintFootnote("unlocks 2 →", Color.Green),
                ),
                preview = lessons.take(BlueprintPlate.PreviewLines - 1),
                more = "+ ${Lessons - BlueprintPlate.PreviewLines + 1} more",
            ),
        )
    }

    private fun ports(area: String, at: Int): List<SurfaceGraphPort> = when {
        at != 0 -> emptyList()
        area == names[0] -> listOf(SurfaceGraphPort("needs:out", true, 1, Color.Green, "1 leads to"))
        else -> listOf(SurfaceGraphPort("needs:in", false, 1, Color.Blue, "1 requires"))
    }

    private fun place(): BlueprintLayout<String> {
        val cards = names.flatMapIndexed { a, area ->
            List(columns * rows) { card(area, it, a * (areaWidth + Street)) }
        }
        val height = cards.maxOf { it.y + it.height } + Margin
        val frames = names.mapIndexed { a, area ->
            val held = List(columns * rows) { id(area, it) }.toSet()
            Frame(area, area, a * (areaWidth + Street), 0.0, areaWidth, height, held, emptyList(), false)
        }
        val from = cards.first()
        val to = cards[columns * rows]
        val y = from.y + BlueprintPlate.PortLine
        val points = listOf(from.x + from.width to y, to.x to y)
        val wire = Link(
            id = "needs",
            from = from.id,
            to = to.id,
            fromPort = "needs:out",
            toPort = "needs:in",
            kind = LinkKind.Wire,
            members = listOf("needs"),
            points = points,
            family = "needs",
        )
        val width = names.size * areaWidth + (names.size - 1) * Street
        return BlueprintLayout("plates", cards.associateBy { it.id }, frames, listOf(wire), width, height)
    }

    private fun card(area: String, at: Int, left: Double): Card {
        val x = left + Margin + at % columns * (BlueprintPlate.Width + Aisle)
        val y = Header + at / columns * (BlueprintPlate.Height + Aisle)
        val shown = if (id(area, at) == open) Lessons else BlueprintPlate.PreviewLines
        val pins = ports(area, at).map { port ->
            Pin(port.key, "needs", port.provides, BlueprintPlate.PortLine, PortWiring.Connected)
        }
        return Card(id(area, at), x, y, BlueprintPlate.Width, BlueprintPlate.height(shown), pins, 0)
    }

    companion object {
        private const val Lessons = 12
        private const val Margin = 48.0
        private const val Aisle = 96.0
        private const val Street = 160.0
        private const val Header = 176.0
        val Light = WireLight(arriving = Color.Blue, leaving = Color.Green, head = 10f)
        val Reading = SurfaceGraphReading(
            tiers = GraphLevels(.28, .28 * .92, .62, .62 * .95),
            wiring = SurfaceGraphWiring.Whisper,
        )

        fun id(area: String, at: Int) = "$area-$at"

        fun title(area: String, at: Int) = "Module ${at + 1} on the $area of a larger system"
    }
}
