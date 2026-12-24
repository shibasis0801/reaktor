@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import dev.shibasis.reaktor.blueprint.BlueprintFace
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintOverlay
import dev.shibasis.reaktor.blueprint.BlueprintOverlays
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.LocalBlueprintOverlays
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphAppearance
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorer
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorerState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphGroup
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphNode
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphReading
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphZoomPolicy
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
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlueprintMultiZoomAndContrastTest {
    @Test
    fun midZoomSummaryPlateSuppressesChildCardFacesAndGlowsAfterMacroTransition() = runBlocking(Dispatchers.Swing) {
        val partA = Card("node:a", 60.0, 120.0, 260.0, 320.0, emptyList(), 0)
        val partB = Card("node:b", 340.0, 120.0, 260.0, 320.0, emptyList(), 0)
        val rootFrame = Frame("zone:root", "Primary Zone", 20.0, 20.0, 620.0, 460.0, setOf(partA.id, partB.id), emptyList(), false)
        val nestedFrame = Frame("group:multi", "Multi-Part Resource", 40.0, 72.0, 580.0, 390.0, setOf(partA.id, partB.id), emptyList(), false, parent = rootFrame.key)
        val layout = BlueprintLayout(
            key = "summary-no-ghost",
            cards = linkedMapOf(partA.id to partA, partB.id to partB),
            frames = listOf(rootFrame, nestedFrame),
            links = emptyList(),
            width = 660.0,
            height = 500.0,
        )
        val nodes = listOf(
            SurfaceGraphNode(partA.id, "Part 1", "10 items", scope = nestedFrame.key, color = Color(0xFFB794F4)),
            SurfaceGraphNode(partB.id, "Part 2", "10 items", scope = nestedFrame.key, color = Color(0xFFB794F4)),
        )
        val groups = listOf(
            SurfaceGraphGroup(rootFrame.key, "Primary Zone", "1 item", color = Color(0xFFB794F4)),
            SurfaceGraphGroup(
                key = nestedFrame.key,
                title = "Multi-Part Resource",
                subtitle = "Author · 20 items",
                color = Color(0xFFB794F4),
                parent = rootFrame.key,
                owner = partA.id,
                summary = listOf("Alpha topic", "Beta topic", "Gamma topic"),
            ),
        )
        // Bright cyan glow applied to both child cards to verify child halos NEVER bleed inside the mid-zoom plate.
        val cyanGlow = Color(0xFF00F0FF)
        val overlays = BlueprintOverlays(
            listOf(BlueprintOverlay("active-frontier", "Frontier", cyanGlow, setOf(partA.id, partB.id), glow = true)),
        )
        val state = SurfaceGraphExplorerState(SurfaceGraphZoomPolicy.Semantic)
        val scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark) {
                val colors = MachineSignal.colors
                CompositionLocalProvider(LocalBlueprintOverlays provides overlays) {
                    SurfaceGraphExplorer(
                        nodes = nodes,
                        links = emptyList(),
                        selectedId = null,
                        appearance = SurfaceGraphAppearance(colors.canvas, colors.surface, colors.textStrong, colors.textMuted, colors.line, colors.controlAccent),
                        state = state,
                        onSelect = {},
                        modifier = Modifier.fillMaxSize(),
                        layout = layout,
                        key = "summary-no-ghost",
                        groups = groups,
                        zoomLevels = SurfaceGraphZoomPolicy.Semantic,
                    )
                }
            }
        }
        var time = 0L
        suspend fun renderFrames(count: Int = 8) = buildList {
            repeat(count) {
                Snapshot.sendApplyNotifications()
                val img = scene.render(++time * 16_666_667L)
                if (it == count - 1) add(img) else img.close()
                delay(5)
            }
        }.single()

        try {
            // Start at macro zoom (level == 0) so child card faces & halos are populated in meshes[CARDS].
            state.restore(120.0, 120.0, 0.16)
            renderFrames().close()
            assertEquals(0, state.presentation?.level)

            // Transition to mid-zoom (level == 1): summary plate must replace child boxes with zero cyan ghost interior lines.
            state.restore(120.0, 120.0, 0.36)
            val image = renderFrames()
            try {
                assertEquals(1, state.presentation?.level)
                val pixels = image.toComposeImageBitmap().toPixelMap()
                val view = state.viewport()
                // Sample a horizontal band through the interior seam between partA (right=320) and partB (left=340)
                // well below the text lines (world y = 360..410, world x = 290..370).
                val sx0 = (view.x + 295.0 * view.zoom).roundToInt()
                val sx1 = (view.x + 365.0 * view.zoom).roundToInt()
                val sy0 = (view.y + 350.0 * view.zoom).roundToInt()
                val sy1 = (view.y + 420.0 * view.zoom).roundToInt()
                var brightCyanInteriorPixels = 0
                for (y in sy0..sy1) {
                    for (x in sx0..sx1) {
                        val px = pixels[x, y]
                        if (px.blue > 0.55f && px.green > 0.50f && px.red < 0.25f) {
                            brightCyanInteriorPixels++
                        }
                    }
                }
                assertEquals(
                    0,
                    brightCyanInteriorPixels,
                    "Mid-zoom summary plate interior must contain zero ghost child card borders or halos",
                )
            } finally {
                image.close()
            }

            // Transition to detail zoom (level == 2): child cards and nested container header expand cleanly.
            state.restore(80.0, 80.0, 0.75)
            renderFrames().close()
            assertEquals(2, state.presentation?.level)
        } finally {
            scene.close()
        }
    }

    @Test
    fun compactTitleOnlySculptedCardsWrapCleanlyAndHideUnreadableMicroText() = runBlocking(Dispatchers.Swing) {
        val card = Card("gate:a", 40.0, 140.0, 284.0, 108.0, emptyList(), 0)
        val frame = Frame("stage:gates", "Capability gates", 20.0, 20.0, 324.0, 260.0, setOf(card.id), emptyList(), false)
        val layout = BlueprintLayout(
            key = "compact-title-only",
            cards = linkedMapOf(card.id to card),
            frames = listOf(frame),
            links = emptyList(),
            width = 364.0,
            height = 300.0,
        )
        val nodes = listOf(
            SurfaceGraphNode(
                id = card.id,
                title = "Concurrency & synchronization",
                subtitle = "",
                scope = frame.key,
                color = Color(0xFF34D399),
                face = BlueprintFace.Prose,
            ),
        )
        val groups = listOf(SurfaceGraphGroup(frame.key, "Capability gates", "0 of 1 solo", color = Color(0xFF34D399)))
        val state = SurfaceGraphExplorerState()
        val scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark) {
                val colors = MachineSignal.colors
                SurfaceGraphExplorer(
                    nodes = nodes,
                    links = emptyList(),
                    selectedId = null,
                    appearance = SurfaceGraphAppearance(colors.canvas, colors.surface, colors.textStrong, colors.textMuted, colors.line, colors.controlAccent),
                    state = state,
                    onSelect = {},
                    modifier = Modifier.fillMaxSize(),
                    layout = layout,
                    key = "compact-title-only",
                    groups = groups,
                    zoomChangesSizeOnly = true,
                    reading = SurfaceGraphReading(dockBelow = Dp.Infinity),
                )
            }
        }
        var time = 0L
        suspend fun frames(count: Int = 8) {
            repeat(count) {
                Snapshot.sendApplyNotifications()
                scene.render(++time * 16_666_667L).close()
                delay(5)
            }
        }

        try {
            // Overview zoom (~0.30x -> 85px x 32px): compact multi-line title wraps inside the card cleanly.
            state.restore(120.0, 120.0, 0.30)
            frames()
            val mid = state.painted()!!
            val midTitle = mid.titles.single { it.card == card.id }
            assertTrue(midTitle.size <= 10.0, "Compact overview title should scale down for multi-line readability: ${midTitle.size}")
            assertTrue(midTitle.box.height >= 20f, "Compact overview title should wrap to 2+ lines inside tall box: ${midTitle.box}")
            val area = mid.areas.single { it.key == frame.key }
            val areaName = requireNotNull(area.name) { "Column header must be painted" }
            val cardBox = mid.cards.single { it.id == card.id }.box
            assertTrue(!areaName.overlaps(cardBox), "Column header must never overlap top card")

            // Micro zoom (~0.15x -> 42px wide): cleanly omit unreadable micro-text fragments.
            state.restore(120.0, 120.0, 0.15)
            frames()
            val micro = state.painted()!!
            assertTrue(micro.titles.none { it.card == card.id }, "Cards narrower than 56px should omit unreadable micro-text")
        } finally {
            scene.close()
        }
    }
}
