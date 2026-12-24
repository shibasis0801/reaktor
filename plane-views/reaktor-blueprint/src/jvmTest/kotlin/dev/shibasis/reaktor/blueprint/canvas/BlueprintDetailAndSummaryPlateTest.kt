@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintMark
import dev.shibasis.reaktor.blueprint.BlueprintOverlay
import dev.shibasis.reaktor.blueprint.BlueprintOverlays
import dev.shibasis.reaktor.blueprint.BlueprintPinLook
import dev.shibasis.reaktor.blueprint.BlueprintRowLook
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphAppearance
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorer
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorerPresentation
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorerState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphGroup
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphNode
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphRow
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphZoomPolicy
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlueprintDetailAndSummaryPlateTest {
    @Test
    fun sharedRowLanesMaintainExactDisjointGapsForSingleAndStackedTicks() {
        val x = 100f
        val middle = 64f
        val width = 320f

        val single = DetailRowGeometry.sharedRowLanes(x, middle, width, tickCount = 1)
        assertEquals(1, single.ticks.size)
        val tick = single.ticks.single()
        assertEquals(x + 2.0f, tick.left, 0.001f)
        assertEquals(x + 4.5f, tick.right, 0.001f)
        assertEquals(x + 11.5f, single.leftPort.centerX, 0.001f)
        assertEquals(3.2f, single.leftPort.radius, 0.001f)
        assertEquals(x + 8.3f, single.leftPort.left, 0.001f)
        assertEquals(x + 14.7f, single.leftPort.right, 0.001f)
        assertEquals(3.8f, single.leftPort.left - tick.right, 0.001f)
        assertEquals(x + 19.0f, single.textLeft, 0.001f)
        assertTrue(single.textLeft > single.leftPort.right, "Text must start cleanly right of input port")
        assertEquals(x + width - 22.0f, single.textRight, 0.001f)
        assertEquals(x + width - 10.0f, single.rightPort.centerX, 0.001f)
        assertEquals(x + width - 13.2f, single.rightPort.left, 0.001f)
        assertTrue(single.rightPort.left > single.textRight, "Text must end cleanly left of output port")

        val stacked = DetailRowGeometry.sharedRowLanes(x, middle, width, tickCount = 2)
        assertEquals(2, stacked.ticks.size)
        val topTick = stacked.ticks[0]
        val bottomTick = stacked.ticks[1]
        assertEquals(x + 2.0f, topTick.left, 0.001f)
        assertEquals(x + 4.5f, topTick.right, 0.001f)
        assertEquals(x + 2.0f, bottomTick.left, 0.001f)
        assertEquals(x + 4.5f, bottomTick.right, 0.001f)
        assertTrue(topTick.bottom < bottomTick.top, "Stacked ticks must split vertically without overlap")
        assertEquals(3.8f, stacked.leftPort.left - topTick.right, 0.001f)
        assertEquals(3.8f, stacked.leftPort.left - bottomTick.right, 0.001f)
    }

    @Test
    fun overlayDecorateUsesPerPinMembershipOnMixedCards() {
        val sharedIn = Pin("row:shared", "Item", provides = false, y = 50.0, wiring = PortWiring.Connected, id = "row:shared")
        val sharedOut = Pin("row:shared", "Item", provides = true, y = 50.0, wiring = PortWiring.Connected, id = "row:shared")
        val ordinaryIn = Pin("pin:ordinary-in", "Signal", provides = false, y = 74.0, wiring = PortWiring.Connected, id = "pin:ordinary-in")
        val ordinaryOut = Pin("pin:ordinary-out", "Signal", provides = true, y = 74.0, wiring = PortWiring.Connected, id = "pin:ordinary-out")
        val card = Card("mixed", 0.0, 0.0, 300.0, 140.0, listOf(sharedIn, sharedOut, ordinaryIn, ordinaryOut), 0)
        val layout = BlueprintLayout("mixed", linkedMapOf(card.id to card), emptyList(), emptyList(), 300.0, 140.0)
        val look = BlueprintCardLook(
            tone = Color.Blue,
            icon = null,
            title = "Mixed card",
            subtitle = "Hybrid pins",
            pins = listOf(
                BlueprintPinLook(Color.Gray, "Shared row", Color.Black, filled = false, connected = true),
                BlueprintPinLook(Color.Gray, "Shared row", Color.Black, filled = false, connected = true),
                BlueprintPinLook(Color.Gray, "Ordinary input", Color.Black, filled = false, connected = true),
                BlueprintPinLook(Color.Gray, "Ordinary output", Color.Black, filled = false, connected = true),
            ),
            rows = listOf(
                BlueprintRowLook("row:shared", BlueprintPinLook(Color.Gray, "Shared row", Color.Black, filled = false)),
            ),
        )
        val overlay = BlueprintOverlay(
            id = "status",
            label = "Active",
            color = Color.Green,
            targets = setOf("row:shared", "pin:ordinary-in", "pin:ordinary-out"),
        )
        val decorated = BlueprintOverlays(listOf(overlay)).prepare(layout).decorate(card, look)

        assertEquals(1, decorated.rows.single().content.marks.size)
        assertEquals(BlueprintMark.Kind.Dot, decorated.rows.single().content.marks.single().kind)
        assertEquals(Color.Green, decorated.rows.single().content.color)

        assertTrue(decorated.pins[0]!!.marks.isEmpty(), "Shared input port must not receive duplicate overlay dot")
        assertFalse(decorated.pins[0]!!.filled, "Shared input port must preserve filled state")
        assertTrue(decorated.pins[1]!!.marks.isEmpty(), "Shared output port must not receive duplicate overlay dot")
        assertFalse(decorated.pins[1]!!.filled, "Shared output port must preserve filled state")

        assertEquals(1, decorated.pins[2]!!.marks.size, "Ordinary input pin on mixed card must keep overlay mark")
        assertTrue(decorated.pins[2]!!.filled, "Ordinary input pin on mixed card must keep overlay fill")
        assertEquals(1, decorated.pins[3]!!.marks.size, "Ordinary output pin on mixed card must keep overlay mark")
        assertTrue(decorated.pins[3]!!.filled, "Ordinary output pin on mixed card must keep overlay fill")
    }

    @Test
    fun summaryPlateVisibleRectClampsPannedPlatesAndSubtractsObstacles() {
        val viewport = Rect(0f, 48f, 1000f, 700f)
        val pannedTop = Rect(120f, -60f, 440f, 240f)
        val banner = Rect(120f, 48f, 340f, 78f)

        val visible = assertNotNull(
            computeSummaryPlateVisibleRect(
                plateRect = pannedTop,
                viewportRect = viewport,
                exclusions = emptyList(),
                banners = listOf(banner),
            ),
        )
        assertEquals(120f, visible.left, 0.01f)
        assertEquals(80f, visible.top, 0.01f)
        assertEquals(440f, visible.right, 0.01f)
        assertEquals(240f, visible.bottom, 0.01f)
        assertFalse(visible.overlaps(banner))

        val fullyCovered = computeSummaryPlateVisibleRect(
            plateRect = Rect(10f, 50f, 90f, 80f),
            viewportRect = viewport,
            exclusions = listOf(Rect(0f, 48f, 100f, 90f)),
            banners = emptyList(),
        )
        assertNull(fullyCovered, "Fully covered plate returns null so child labels are not suppressed")
    }

    @Test
    fun summaryPlateSpineWidthAndSemanticZoomPolicyMatchSpecification() {
        assertTrue(summaryPlateSpineWidth(isLight = true) in 2.5f..3.0f)
        assertTrue(summaryPlateSpineWidth(isLight = false) in 2.5f..3.0f)

        val policy = SurfaceGraphZoomPolicy.Semantic
        for (start in listOf(null, 0, 1, 2)) {
            assertEquals(0, resolveZoomLevel(0.05, policy, start))
            assertEquals(0, resolveZoomLevel(0.18, policy, start))
            assertEquals(0, resolveZoomLevel(0.22, policy, start))
            assertEquals(1, resolveZoomLevel(0.23, policy, start))
            assertEquals(1, resolveZoomLevel(0.33, policy, start))
            assertEquals(1, resolveZoomLevel(0.48, policy, start))
            assertEquals(2, resolveZoomLevel(0.49, policy, start))
            assertEquals(2, resolveZoomLevel(0.62, policy, start))
            assertEquals(2, resolveZoomLevel(1.15, policy, start))
        }

        val state = SurfaceGraphExplorerState(SurfaceGraphZoomPolicy.Semantic)
        assertEquals(0, state.level(0.22))
        assertEquals(1, state.level(0.23))
        assertEquals(1, state.level(0.48))
        assertEquals(2, state.level(0.49))
        assertEquals(1, state.level(0.48))
        assertEquals(0, state.level(0.22))
    }

    @Test
    fun midZoomSummaryPlateClickResolvesGapAndHiddenChunkToCanonicalContainerOwner() = runBlocking(Dispatchers.Swing) {
        val primary = Card("item:main", 60.0, 110.0, 260.0, 220.0, emptyList(), 0)
        val secondary = Card("item:page-1", 380.0, 110.0, 260.0, 220.0, emptyList(), 0)
        val rootFrame = Frame("zone:root", "Zone", 20.0, 20.0, 680.0, 360.0, setOf(primary.id, secondary.id), emptyList(), false)
        val nestedFrame = Frame("container:main", "Primary Container", 40.0, 70.0, 620.0, 280.0, setOf(primary.id, secondary.id), emptyList(), false, parent = rootFrame.key)
        val layout = BlueprintLayout(
            key = "summary-hit",
            cards = linkedMapOf(primary.id to primary, secondary.id to secondary),
            frames = listOf(rootFrame, nestedFrame),
            links = emptyList(),
            width = 720.0,
            height = 400.0,
        )
        val nodes = listOf(
            SurfaceGraphNode(primary.id, "Chunk 1", "Summary 1", scope = nestedFrame.key),
            SurfaceGraphNode(secondary.id, "Chunk 2", "Summary 2", scope = nestedFrame.key),
        )
        val groups = listOf(
            SurfaceGraphGroup(rootFrame.key, "Zone", ""),
            SurfaceGraphGroup(
                key = nestedFrame.key,
                title = "Primary Container",
                subtitle = "Container · 2 parts",
                color = Color(0xFF344F7A),
                parent = rootFrame.key,
                owner = primary.id,
                summary = listOf("First highlight", "Second highlight"),
            ),
        )

        val presentation = SurfaceGraphExplorerPresentation(layout, nodes, emptyList(), groups)
        assertEquals(primary.id, presentation.canonicalTarget(secondary.id, summaryMode = true))
        assertEquals(secondary.id, presentation.canonicalTarget(secondary.id, summaryMode = false))
        assertNull(
            presentation.look(secondary, SurfaceGraphAppearance(Color.White, Color.White, Color.Black, Color.Gray, Color.Gray, Color.Blue), null, emptySet(), null)!!.icon,
            "Nested child chunk card with no explicit icon omits repeated fallback icon",
        )

        val selected = mutableStateOf<String?>(null)
        val state = SurfaceGraphExplorerState(SurfaceGraphZoomPolicy.Semantic)
        val scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark) {
                val colors = MachineSignal.colors
                SurfaceGraphExplorer(
                    nodes = nodes,
                    links = emptyList(),
                    selectedId = selected.value,
                    appearance = SurfaceGraphAppearance(colors.canvas, colors.surface, colors.textStrong, colors.textMuted, colors.line, colors.controlAccent),
                    state = state,
                    onSelect = { selected.value = it },
                    modifier = Modifier.fillMaxSize(),
                    layout = layout,
                    key = "summary-hit",
                    groups = groups,
                    zoomLevels = SurfaceGraphZoomPolicy.Semantic,
                )
            }
        }
        var time = 0L
        suspend fun frames() {
            repeat(12) {
                Snapshot.sendApplyNotifications()
                scene.render(++time * 16_666_667L).close()
                delay(5)
            }
        }
        fun clickWorld(wx: Double, wy: Double) {
            val view = state.viewport()
            val point = Offset((view.x + wx * view.zoom).toFloat(), (view.y + wy * view.zoom).toFloat())
            scene.sendPointerEvent(
                PointerEventType.Press,
                point,
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary,
            )
            scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
        }
        try {
            frames()
            state.restore(120.0, 120.0, 0.35)
            frames()
            // Click directly in the horizontal gap between hidden child cards (x = 350, y = 200).
            clickWorld(350.0, 200.0)
            frames()
            assertEquals(primary.id, selected.value, "Clicking gap inside mid-zoom summary plate must select canonical owner")

            selected.value = null
            frames()
            // Click over the hidden second chunk card inside the summary plate (x = 500, y = 200).
            clickWorld(500.0, 200.0)
            frames()
            assertEquals(primary.id, selected.value, "Clicking hidden child chunk at mid-zoom must resolve to canonical owner")
        } finally {
            scene.close()
        }
    }

    @Test
    fun neutralDefaultGroupCountLabelUsesItemsAndSupportsHostOverride() {
        val defaultCount: (Int) -> String = { count -> "$count items" }
        assertEquals("0 items", defaultCount(0))
        assertEquals("4 items", defaultCount(4))
        val customCount: (Int) -> String = { count -> if (count == 1) "1 module" else "$count modules" }
        assertEquals("1 module", customCount(1))
        assertEquals("3 modules", customCount(3))
    }
}
