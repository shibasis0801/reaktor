@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import dev.shibasis.reaktor.blueprint.*
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSymbol
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlinx.coroutines.Dispatchers
import javax.swing.SwingUtilities
import kotlin.jvm.internal.CallableReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BlueprintLowZoomLabelTest {
    @Test
    fun screenCardLabelEligibilityCoversAllLowZoomLevelsAndStopsAboveLegibleThreshold() {
        assertTrue(shouldShowScreenCardLabels(level = 0, zoom = 0.08, mapDetail = true))
        assertTrue(shouldShowScreenCardLabels(level = 1, zoom = 0.22, mapDetail = true))
        assertTrue(shouldShowScreenCardLabels(level = 1, zoom = 0.44, mapDetail = true))
        assertFalse(shouldShowScreenCardLabels(level = 2, zoom = 0.50, mapDetail = true))
        assertTrue(shouldShowScreenCardLabels(level = 2, zoom = 0.50, mapDetail = false))
        assertFalse(shouldShowScreenCardLabels(level = 2, zoom = CardLabelZoomThreshold, mapDetail = false))
        assertFalse(shouldShowScreenCardLabels(level = 2, zoom = 1.0, mapDetail = true))
        assertFalse(shouldShowScreenCardLabels(level = 0, zoom = 0.0))
        assertFalse(shouldShowScreenCardLabels(level = 0, zoom = Double.NaN))
    }

    @Test
    fun readableZoomStillResolvesWhenPinOrSubtitleEllipsizes() {
        val card = Card(
            id = "service-gateway",
            x = 40.0,
            y = 60.0,
            width = 272.0,
            height = 96.0,
            pins = listOf(Pin("long-dep", "String", false, 64.0, PortWiring.Connected)),
            folded = 0,
        )
        val layout = BlueprintLayout(
            "ellipsized-readable",
            mapOf(card.id to card),
            emptyList(),
            emptyList(),
            12_000.0,
            8_000.0,
        )
        val canvas = GraphCanvasState(.01..4.0)
        lateinit var scene: ImageComposeScene
        var time = 0L
        fun settle() = repeat(24) {
            edt { Snapshot.sendApplyNotifications(); scene.render(++time * 16_666_667L).close() }
            Thread.sleep(3)
        }
        edt {
            scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    BlueprintCanvas(
                        layout = layout,
                        canvas = canvas,
                        highlight = emptySet(),
                        selected = null,
                        linkStyle = { Blueprint.link(Color.Blue, false, false) },
                        frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "") },
                        cardLook = {
                            BlueprintCardLook(
                                tone = Color.Blue,
                                icon = SurfaceGraphSymbol,
                                title = "api-gateway",
                                subtitle = "Worker · very long subtitle description that definitely overflows the card width",
                                pins = listOf(
                                    BlueprintPinLook(
                                        Color.Blue,
                                        "very_long_ellipsized_service_dependency_binding_identifier_that_overflows_card",
                                        Color.Black,
                                        true,
                                    ),
                                ),
                            )
                        },
                        onCardClick = {},
                        onLinkClick = {},
                        onPaneClick = {},
                        initialFit = {
                            canvas.fitReadable(listOf(Area(0.0, 0.0, 12_000.0, 8_000.0)), card)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            settle()
            val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
            val readable = assertNotNull(
                painter.readableZoom(card.x, card.y, card.width, card.height),
                "Ellipsized pins or subtitles must not disable readableZoom",
            )
            assertTrue(readable in 0.78..1.0, "Expected title-based readable zoom in 0.78..1.0, got $readable")
            assertEquals(readable, canvas.zoom, 0.01)
        } finally {
            edt { scene.close() }
        }
    }

    @Test
    fun lowZoomScreenSpaceCardLabelsRenderRegardlessOfFixedFrameLabelsOrMapLayers() {
        val cards = List(6) { index ->
            Card(
                id = "node-$index",
                x = 24.0 + (index % 3) * 320.0,
                y = 48.0 + (index / 3) * 120.0,
                width = 272.0,
                height = 72.0,
                pins = emptyList(),
                folded = 0,
            )
        }
        val frame = Frame("scope", "Core", 0.0, 0.0, 1020.0, 320.0, cards.map { it.id }.toSet(), emptyList(), false)
        val layout = BlueprintLayout("low-zoom-pills", cards.associateBy { it.id }, listOf(frame), emptyList(), 1100.0, 400.0)
        for (mapLabels in listOf(false, true)) {
            val canvas = GraphCanvasState(.002..4.0)
            lateinit var scene: ImageComposeScene
            var time = 0L
            fun settle() = repeat(20) {
                edt { Snapshot.sendApplyNotifications(); scene.render(++time * 16_666_667L).close() }
                Thread.sleep(3)
            }
            edt {
                scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                    MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                        CompositionLocalProvider(LocalBlueprintMapLabels provides mapLabels) {
                            BlueprintCanvas(
                                layout = layout,
                                canvas = canvas,
                                highlight = emptySet(),
                                selected = null,
                                linkStyle = { Blueprint.link(Color.Blue, false, false) },
                                frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "${it.nodes.size} nodes") },
                                cardLook = { BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, "Service ${it.id}", "Component") },
                                onCardClick = {},
                                onLinkClick = {},
                                onPaneClick = {},
                                modifier = Modifier.fillMaxSize(),
                                mapDetail = true,
                                mapLayers = false,
                                denseOverview = true,
                            )
                        }
                    }
                }
            }
            try {
                settle()
                val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
                // At level == 1 (zoom = 0.28): EVERY visible card renders clipped in-card text with ZERO
                // floating overflow pills spilling over neighbor cards.
                edt { canvas.restore(80.0, 140.0, 0.28) }
                settle()
                @Suppress("UNCHECKED_CAST")
                val midZoomIndices = field(painter, "cardLabelIndices") as Set<Int>
                @Suppress("UNCHECKED_CAST")
                val midZoomOverflowPills = field(painter, "cardLabelsPlaced") as List<Rect>
                assertEquals(
                    cards.size,
                    midZoomIndices.size,
                    "All ${cards.size} visible cards must render crisp in-card titles at zoom=0.28 (mapLabels=$mapLabels)",
                )
                assertTrue(
                    midZoomOverflowPills.isEmpty(),
                    "Unselected level-1 cards must not draw floating overflow pills across neighbors (mapLabels=$mapLabels)",
                )
                // At level == 2 (zoom = 0.60 and 1.0 with mapDetail = true): screen-space overlays yield cleanly
                // to world-space detail cards with zero double-text pills.
                for (highZoom in listOf(0.60, 1.0)) {
                    edt { canvas.restore(80.0, 140.0, highZoom) }
                    settle()
                    @Suppress("UNCHECKED_CAST")
                    val highZoomPlaced = field(painter, "cardLabelsPlaced") as List<Rect>
                    @Suppress("UNCHECKED_CAST")
                    val highZoomIndices = field(painter, "cardLabelIndices") as Set<Int>
                    assertTrue(
                        highZoomPlaced.isEmpty() && highZoomIndices.isEmpty(),
                        "Screen-space card labels must yield to world-space detail at zoom=$highZoom (mapLabels=$mapLabels)",
                    )
                }
            } finally {
                edt { scene.close() }
            }
        }
    }

    @Test
    fun overviewFrameBannerAnchorsAtTopEdgeInsteadOfDroppingWhenHeaderShrinks() {
        val topCard = Card("c1", 20.0, 36.0, 272.0, 72.0, emptyList(), 0)
        val bottomCard = Card("c2", 20.0, 176.0, 272.0, 72.0, emptyList(), 0)
        val topFrame = Frame("f1", "Ingress", 0.0, 0.0, 320.0, 124.0, setOf(topCard.id), emptyList(), false)
        val bottomFrame = Frame("f2", "Workers", 0.0, 140.0, 320.0, 124.0, setOf(bottomCard.id), emptyList(), false)
        val layout = BlueprintLayout(
            "tight-overview-banners",
            linkedMapOf(topCard.id to topCard, bottomCard.id to bottomCard),
            listOf(topFrame, bottomFrame),
            emptyList(),
            400.0,
            320.0,
        )
        val canvas = GraphCanvasState(.002..4.0)
        lateinit var scene: ImageComposeScene
        var time = 0L
        fun settle() = repeat(20) {
            edt { Snapshot.sendApplyNotifications(); scene.render(++time * 16_666_667L).close() }
            Thread.sleep(3)
        }
        edt {
            scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    CompositionLocalProvider(LocalBlueprintMapLabels provides true) {
                        BlueprintCanvas(
                            layout = layout,
                            canvas = canvas,
                            highlight = emptySet(),
                            selected = null,
                            linkStyle = { Blueprint.link(Color.Blue, false, false) },
                            frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "${it.nodes.size} nodes") },
                            cardLook = { BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, "Card ${it.id}", "Worker") },
                            onCardClick = {},
                            onLinkClick = {},
                            onPaneClick = {},
                            modifier = Modifier.fillMaxSize(),
                            mapDetail = true,
                            mapLayers = true,
                        )
                    }
                }
            }
        }
        try {
            settle()
            edt { canvas.restore(80.0, 140.0, 0.22) }
            settle()
            val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
            val placed = painter.prepareFrameLabels(canvas.viewport(), Size(1200f, 800f))
            val first = assertNotNull(placed[0], "Top frame banner must remain visible at overview zoom")
            val second = assertNotNull(placed[1], "Second stacked frame banner must anchor at its top edge instead of dropping")
            assertFalse(first.overlaps(second), "Anchored overview banners must not overlap each other: $first vs $second")
        } finally {
            edt { scene.close() }
        }
    }

    @Test
    fun frameBannersNeverOverlapFloatingDockLabelExclusions() {
        val card = Card("c1", 20.0, 48.0, 272.0, 72.0, emptyList(), 0)
        val frame = Frame("f1", "Origin Runtime", 0.0, 0.0, 360.0, 200.0, setOf(card.id), emptyList(), false)
        val layout = BlueprintLayout(
            "dock-exclusion",
            mapOf(card.id to card),
            listOf(frame),
            emptyList(),
            400.0,
            240.0,
        )
        val dockExclusion = Rect(60f, 32f, 640f, 72f)
        val canvas = GraphCanvasState(.002..4.0)
        lateinit var scene: ImageComposeScene
        var time = 0L
        fun settle() = repeat(20) {
            edt { Snapshot.sendApplyNotifications(); scene.render(++time * 16_666_667L).close() }
            Thread.sleep(3)
        }
        edt {
            scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    CompositionLocalProvider(LocalBlueprintMapLabels provides true) {
                        BlueprintCanvas(
                            layout = layout,
                            canvas = canvas,
                            highlight = emptySet(),
                            selected = null,
                            linkStyle = { Blueprint.link(Color.Blue, false, false) },
                            frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "1 of 3 done") },
                            cardLook = { BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, "Task", "Item") },
                            onCardClick = {},
                            onLinkClick = {},
                            onPaneClick = {},
                            modifier = Modifier.fillMaxSize(),
                            mapDetail = true,
                            mapLayers = true,
                            labelExclusions = listOf(dockExclusion),
                        )
                    }
                }
            }
        }
        try {
            settle()
            for (zoom in listOf(0.14, 0.28, 0.60, 1.0)) {
                edt { canvas.restore(80.0, 52.0, zoom) }
                settle()
                val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
                val placed = painter.prepareFrameLabels(canvas.viewport(), Size(1200f, 800f))
                val banner = placed[0]
                if (banner != null) {
                    assertFalse(
                        banner.overlaps(dockExclusion),
                        "Frame banner $banner must never overlap floating dock $dockExclusion at zoom=$zoom",
                    )
                }
            }
        } finally {
            edt { scene.close() }
        }
    }

    @Test
    fun lowZoomCardsWithDualAgentsAndProgressRenderCleanlyAcrossAllZoomLevels() {
        val cards = List(4) { index ->
            Card(
                id = "dag-$index",
                x = 24.0 + index * 310.0,
                y = 48.0,
                width = 272.0,
                height = 96.0,
                pins = emptyList(),
                folded = 0,
            )
        }
        val frame = Frame("scope", "Phase 0", 0.0, 0.0, 1280.0, 220.0, cards.map { it.id }.toSet(), emptyList(), false)
        val layout = BlueprintLayout("dual-agent-progress", cards.associateBy { it.id }, listOf(frame), emptyList(), 1320.0, 260.0)
        val portrait = androidx.compose.ui.graphics.ImageBitmap(32, 32)
        val planner = BlueprintAgent(portrait, "Antigravity", BlueprintAgent.Activity.Assigned, role = "Planner")
        val executor = BlueprintAgent(portrait, "Opus 5.5", BlueprintAgent.Activity.Live, effort = "max", planner = planner)
        val canvas = GraphCanvasState(.002..4.0)
        lateinit var scene: ImageComposeScene
        var time = 0L
        fun settle() = repeat(16) {
            edt { Snapshot.sendApplyNotifications(); scene.render(++time * 16_666_667L).close() }
            Thread.sleep(2)
        }
        edt {
            scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    BlueprintCanvas(
                        layout = layout,
                        canvas = canvas,
                        highlight = emptySet(),
                        selected = null,
                        linkStyle = { Blueprint.link(Color.Blue, false, false) },
                        frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "${it.nodes.size} tasks") },
                        cardLook = { card ->
                            val idx = card.id.removePrefix("dag-").toInt()
                            BlueprintCardLook(
                                tone = if (idx == 0) Color(0xFF34D399) else Color(0xFF38BDF8),
                                icon = SurfaceGraphSymbol,
                                title = "Task ${card.id}",
                                subtitle = "Progress details",
                                progress = when (idx) {
                                    0 -> 1.0f
                                    1 -> 0.58f
                                    2 -> 0.35f
                                    else -> 0.0f
                                },
                                agent = if (idx < 3) executor else null,
                            )
                        },
                        onCardClick = {},
                        onLinkClick = {},
                        onPaneClick = {},
                        modifier = Modifier.fillMaxSize(),
                        mapDetail = true,
                    )
                }
            }
        }
        try {
            settle()
            val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
            for (zoom in listOf(0.10, 0.28, 0.85)) {
                edt { canvas.restore(60.0, 100.0, zoom) }
                settle()
                if (zoom == 0.28) {
                    @Suppress("UNCHECKED_CAST")
                    val labeled = field(painter, "cardLabelIndices") as Set<Int>
                    assertEquals(cards.size, labeled.size, "All cards with dual icons and progress must render at level 1")
                }
            }
        } finally {
            edt { scene.close() }
        }
    }

    private fun field(value: Any, name: String): Any? {
        val type = generateSequence(value.javaClass as Class<*>?) { it.superclass }
            .first { candidate -> candidate.declaredFields.any { it.name == name } }
        return type.getDeclaredField(name).let { it.isAccessible = true; it.get(value) }
    }

    private fun edt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)
}
