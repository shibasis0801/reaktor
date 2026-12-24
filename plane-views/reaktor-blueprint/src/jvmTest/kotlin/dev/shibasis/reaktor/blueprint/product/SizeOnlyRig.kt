@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.product

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.routing.LayoutRouter
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import dev.shibasis.reaktor.ui.machinesignal.colors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing

/** A map to mount: its scene, and how it wants to be read. */
internal interface RigGraph {
    val nodes: List<SurfaceGraphNode>
    val links: List<SurfaceGraphLink>
    val groups: List<SurfaceGraphGroup>
    val layout: BlueprintLayout<String>
    val reading: SurfaceGraphReading get() = SurfaceGraphReading.Standard
    val sizeOnly: Boolean get() = true
}

/** A mounted map, by default one whose zoom changes sizes only, with the few gestures tests need. Sizes are in surface units. */
internal class SizeOnlyRig(
    val graph: RigGraph,
    private val density: Float = 1f,
    private val size: IntSize = IntSize(1000, 700),
) {
    val layout: BlueprintLayout<String> get() = graph.layout
    val state = SurfaceGraphExplorerState()
    val selected = mutableStateOf<String?>(null)
    private var time = 0L
    private val scene = ImageComposeScene(
        (size.width * density).toInt(), (size.height * density).toInt(), Density(density),
        coroutineContext = Dispatchers.Unconfined,
    ) { Map() }

    fun run(test: suspend (SizeOnlyRig) -> Unit) = runBlocking(Dispatchers.Swing) {
        try {
            frames()
            test(this@SizeOnlyRig)
        } finally {
            scene.close()
        }
    }

    /** Puts a card in the middle of the free part of the view, without the glide a reader would see. */
    suspend fun look(id: String, y: Double, zoom: Double) {
        val card = layout.cards.getValue(id)
        val middle = Offset(
            ((state.insetStart + size.width - state.insetEnd) / 2).toFloat(),
            ((state.insetTop + size.height - state.insetBottom) / 2).toFloat(),
        )
        state.restore(middle.x - (card.x + card.width / 2) * zoom, middle.y - (card.y + y) * zoom, zoom)
        frames(6)
    }

    suspend fun click(id: String, x: Double, y: Double, type: PointerType = PointerType.Mouse) {
        val card = layout.cards.getValue(id)
        val view = state.viewport()
        val at = Offset(
            ((view.x + (card.x + x) * view.zoom) * density).toFloat(),
            ((view.y + (card.y + y) * view.zoom) * density).toFloat(),
        )
        if (type == PointerType.Mouse) scene.sendPointerEvent(PointerEventType.Move, at)
        scene.sendPointerEvent(
            PointerEventType.Press,
            at,
            type = type,
            buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary,
        )
        scene.sendPointerEvent(PointerEventType.Release, at, type = type, button = PointerButton.Primary)
        frames()
    }

    suspend fun frames(count: Int = 12) = repeat(count) {
        Snapshot.sendApplyNotifications()
        scene.render(++time * 16_666_667L).close()
        delay(4)
    }

    /** The picture on screen, one pixel for each surface unit times the density. */
    fun pixels(): PixelMap = scene.render(++time * 16_666_667L).use { it.toComposeImageBitmap().toPixelMap() }

    @Composable
    private fun Map() = MachineSignalSurface(
        MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark,
    ) {
        val colors = MachineSignal.colors
        SurfaceGraphExplorer(
            graph.nodes,
            graph.links,
            selected.value,
            SurfaceGraphAppearance(
                colors.canvas, colors.surface, colors.textStrong, colors.textMuted, colors.line, colors.controlAccent,
            ),
            state,
            { selected.value = it },
            Modifier.fillMaxSize(),
            layout = layout,
            key = "size-only",
            groups = graph.groups,
            zoomChangesSizeOnly = graph.sizeOnly,
            reading = graph.reading,
        )
    }
}

/** Cards in rows inside one area. Each edge joins a port of its own family, one row of ports for each family. */
internal class SizeOnlyGraph(
    ids: List<String>,
    columns: Int,
    val edges: List<BlueprintEdge>,
    title: (String) -> String,
) : RigGraph {
    override val nodes = ids.map { id -> SurfaceGraphNode(id, title(id), "Some text", "area", Color.Cyan, ports = ports(id)) }
    override val links = edges.map { SurfaceGraphLink(it.id, it.from, it.to) }
    override val groups = listOf(SurfaceGraphGroup("area", "Area"))
    override val layout: BlueprintLayout<String> = place(ids, columns)

    private fun place(ids: List<String>, columns: Int): BlueprintLayout<String> {
        val cards = ids.mapIndexed { at, id -> card(id, 40.0 + at % columns * 420.0, 80.0 + at / columns * 140.0) }
        val width = cards.maxOf { it.x + it.width } + 40.0
        val height = cards.maxOf { it.y + it.height } + 48.0
        val area = Frame("area", "Area", 0.0, 0.0, width, height, ids.toSet(), emptyList(), false)
        return BlueprintLayout("size-only", cards.associateBy { it.id }, listOf(area), emptyList(), width, height)
            .let { it.copy(links = LayoutRouter(it).route(edges)) }
    }

    private fun ports(id: String): List<SurfaceGraphPort> = edges.flatMap { edge ->
        val color = if (edge.family == "first") Color.Cyan else Color.Magenta
        listOfNotNull(
            edge.fromPort?.takeIf { edge.from == id }?.let { SurfaceGraphPort(it, true, 1, color, "1 leading on") },
            edge.toPort?.takeIf { edge.to == id }?.let { SurfaceGraphPort(it, false, 1, color, "1 leading here") },
        )
    }

    private fun card(id: String, x: Double, y: Double) = Card(
        id, x, y, 272.0, 92.0,
        ports(id).map { port ->
            val row = if (port.key.startsWith("first")) 19.0 else 55.0
            Pin(port.key, "relation", port.provides, row, PortWiring.Connected)
        },
        0,
        pinHeader = 10.0,
    )

    companion object {
        /** Three cards in a row: a leads to b, and b to c. */
        fun chain() = SizeOnlyGraph(
            listOf("a", "b", "c"),
            columns = 3,
            listOf(
                BlueprintEdge("first", "a", "b", "first:out", "first:in", family = "first"),
                BlueprintEdge("next", "b", "c", "next:out", "next:in", family = "next"),
            ),
        ) { "Card $it" }

        /** An overview of [count] cards, each with a title of its own. */
        fun overview(count: Int, columns: Int): SizeOnlyGraph {
            val ids = List(count) { "card$it" }
            return SizeOnlyGraph(ids, columns, emptyList()) { "Long title number ${it.removePrefix("card")}" }
        }
    }
}
