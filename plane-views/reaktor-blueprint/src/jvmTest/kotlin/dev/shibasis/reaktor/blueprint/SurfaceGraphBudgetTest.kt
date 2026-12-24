@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.canvas.BlueprintPainter
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphEngine
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphPen
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSymbol
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import dev.shibasis.reaktor.ui.machinesignal.colors
import kotlinx.coroutines.Dispatchers
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class SurfaceGraphBudgetTest {
    @Test fun slowStationaryFrameFinishesDirtyMeshesThenStopsRequestingPaints() {
        lateinit var engine: BudgetEngine
        lateinit var scene: ImageComposeScene
        val tick = mutableIntStateOf(0)
        var time = 0L
        fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
        fun frame(): Color {
            var pixel = Color.Transparent
            edt {
                tick.intValue++
                Snapshot.sendApplyNotifications()
                scene.render(++time * 16_666_667L).use { image ->
                    pixel = image.toComposeImageBitmap().toPixelMap()[40, 40]
                }
            }
            return pixel
        }
        edt {
            scene = ImageComposeScene(180, 120, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                val graphics = LocalGraphicsContext.current
                engine = remember(graphics) { BudgetEngine(graphics) }
                Canvas(Modifier.fillMaxSize()) { tick.intValue; engine.draw(this) }
            }
        }
        try {
            assertEquals(Color.Red, frame())
            engine.drain()
            Thread.sleep(150) // Camera settling is a real 120ms engine contract.
            assertEquals(Color.Red, frame())
            assertFalse(engine.drain(), "A clean slow frame must become idle")

            edt { engine.repaint(Color.Blue); engine.view = Viewport(x = 1.0) }
            val painted = engine.faces
            assertEquals(Color.Red, frame(), "Moving keeps the existing small-budget deferral")
            assertEquals(painted, engine.faces)
            assertTrue(engine.drain(), "Deferred dirty geometry must request completion")
            Thread.sleep(150)

            assertEquals(Color.Blue, frame(), "Stationary geometry must finish even with a 500ms elapsed budget")
            assertEquals(painted + 1, engine.faces)
            assertFalse(engine.meshesDirty)
            engine.drain()
            repeat(3) {
                assertEquals(Color.Blue, frame())
                assertFalse(engine.drain(), "Completed meshes must not create an idle paint loop")
            }
        } finally {
            edt { engine.release(); scene.close() }
        }
    }

    @Test fun coldWorldCardDrawsItsDetailOnTheFirstPanFrame() {
        lateinit var scene: ImageComposeScene
        lateinit var engine: BudgetEngine
        var time = 0L
        fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
        fun frame(): Color {
            var pixel = Color.Transparent
            edt {
                Snapshot.sendApplyNotifications()
                scene.render(++time * 16_666_667L).use { image ->
                    pixel = image.toComposeImageBitmap().toPixelMap()[40, 40]
                }
            }
            return pixel
        }
        edt {
            scene = ImageComposeScene(180, 120, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                val graphics = LocalGraphicsContext.current
                engine = remember(graphics) { BudgetEngine(graphics, worldPictures = true) }
                Canvas(Modifier.fillMaxSize()) { engine.draw(this) }
            }
        }
        try {
            assertEquals(Color.Red, frame())
            edt { engine.detailRecords.clear(); engine.view = Viewport(x = -1100.0) }
            assertEquals(Color.Blue, frame(), "A cold card revealed by panning must not flash a placeholder")
            assertEquals(listOf(1), engine.detailRecords, "Only the newly visible picture needs immediate recording")
            repeat(4) { assertEquals(Color.Blue, frame()) }
        } finally {
            edt { engine.release(); scene.close() }
        }
    }

    /**
     * The original idle reproductions: Graph republished an equal reading every second, Auth rebuilt its unchanged
     * access overlay on every refresh tick, and Agent rebuilt its plan status badge and highlight. Every frame here
     * rebuilds such a value-equal scene. None of the three may mutate the painter or a pixel, and the one real
     * change each pane can make must still register.
     */
    @Test fun equalSceneRebuildsOnGraphAuthAndAgentMutateNothingWhileIdle() {
        val idle = IdlePane.entries.associateWith { idleMutations(it, change = false) }
        assertEquals(emptyMap(), idle.filterValues { it > 0 }, "0/3 panes may mutate while idle")
        IdlePane.entries.forEach { pane -> assertTrue(idleMutations(pane, change = true) > 0, "$pane: a real change must register") }
    }

    /** Mutations over 120 rebuilt frames once the scene settled: versions, scene, records, measurements and pixels. */
    private fun idleMutations(pane: IdlePane, change: Boolean): Long {
        var mutations = 0L
        SwingUtilities.invokeAndWait {
            val tick = mutableIntStateOf(0)
            var changed by mutableStateOf(false)
            lateinit var painter: BlueprintPainter
            val scene = ImageComposeScene(700, 340, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    val graphics = LocalGraphicsContext.current
                    val resolver = LocalFontFamilyResolver.current
                    val direction = LocalLayoutDirection.current
                    val colors = MachineSignal.colors
                    painter = remember {
                        BlueprintPainter(
                            graphics, TextMeasurer(resolver, Density(1f), direction),
                            BlueprintType(FontFamily.Default, FontFamily.Monospace, TextStyle.Default),
                            colors, mapDetail = true, pictureBudgetBytes = 64L * 1024 * 1024,
                        )
                    }
                    tick.intValue
                    val next = pane.scene(changed)
                    SideEffect {
                        painter.sync(next.layout, next.looks, emptyList(), emptyList(), next.styles, next.selected, next.highlight, emptyMap())
                    }
                    LaunchedEffect(painter) { painter.run() }
                    DisposableEffect(painter) { onDispose { painter.release() } }
                    Canvas(Modifier.fillMaxSize()) {
                        painter.version.intValue
                        painter.draw(this, Viewport(), size, 1f, 0f, emptyList())
                    }
                }
            }
            try {
                var time = 0L
                val pixels = IntArray(700 * 340)
                fun frame(): IntArray {
                    tick.intValue++
                    Snapshot.sendApplyNotifications()
                    return scene.render(++time * 16_666_667L).use { image -> pixels.also { image.toComposeImageBitmap().readPixels(it) } }
                }
                frame()
                val trace = painter.renderTrace
                var stable = 0
                for (i in 1..300) {
                    val before = trace.versionChanges
                    frame()
                    stable = if (!trace.actionablePendingWork && before == trace.versionChanges) stable + 1 else 0
                    if (stable == 30) break
                }
                assertEquals(30, stable, "$pane never settled")
                val baseline = frame().copyOf()
                fun counters() = listOf(trace.versionChanges, trace.invalidations, trace.sceneRevision, trace.pictureRecords,
                    trace.meshRecords, trace.faceMeasurements, trace.idleVersionChanges)
                val settled = counters()
                if (change) changed = true
                repeat(120) { if (!frame().contentEquals(baseline)) mutations++ }
                mutations += counters().zip(settled).sumOf { (now, then) -> now - then }
            } finally {
                scene.close()
            }
        }
        return mutations
    }

    private enum class IdlePane {
        Graph, Auth, Agent;

        /** One tick's rebuild: new objects holding the same values, unless [changed] makes this pane's real change. */
        fun scene(changed: Boolean): IdleScene {
            val pin = Pin("out", "Int", true, 74.0, PortWiring.Connected)
            val cards = List(12) { i ->
                val moved = if (this == Graph && changed && i == 5) 40.0 else 0.0
                Card("n$i", i % 4 * 170.0 + 4 + moved, i / 4 * 110.0 + 4, 160.0, 100.0, listOf(pin.copy()), 0)
            }
            val links = List(cards.size - 1) { i ->
                val from = cards[i]
                val to = cards[i + 1]
                Link("e$i", from.id, to.id, "out", null, LinkKind.Wire, emptyList(),
                    listOf(from.x + from.width to from.y + 74, to.x to to.y + 74))
            }
            val access = if (this == Auth && changed) Color(0xFFFFA000) else Color(0xFF2E7D32)
            val looks = cards.mapIndexed { i, card ->
                val port = if (this == Auth) BlueprintPinLook(access, "read · Allowed", Color.Black, true)
                    else BlueprintPinLook(Color.Red, "Port", Color.Black, true)
                val status = if (this == Agent && i == 4) {
                    listOf(BlueprintMark(if (changed) "Done" else "Running", Color(0xFF2E7D32), BlueprintMark.Kind.Badge))
                } else emptyList()
                BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, card.id, "Service", pins = listOf(port), marks = status,
                    selected = this == Agent && card.id == "n2")
            }
            return IdleScene(
                BlueprintLayout("scene", cards.associateBy { it.id }, emptyList(), links, 700.0, 340.0),
                looks,
                links.map { Blueprint.link(if (this == Auth) access else Color.Blue, highlighting = false, lit = false) },
                "n2".takeIf { this == Agent },
                if (this == Agent) setOf("n1", "n2", "n3") else emptySet(),
            )
        }
    }

    private data class IdleScene(
        val layout: BlueprintLayout<String>,
        val looks: List<BlueprintCardLook>,
        val styles: List<LinkStyle>,
        val selected: String?,
        val highlight: Set<String>,
    )

    private class BudgetEngine(graphics: GraphicsContext, override val worldPictures: Boolean = false) : SurfaceGraphEngine(graphics, scaled = true) {
        var view by mutableStateOf(Viewport())
        val detailRecords = mutableListOf<Int>()
        var faces = 0
        private var tone = Color.Red
        val meshesDirty get() = dirty.any { it }
        override val warmups = 0
        override val warmable = false
        override val canvas = Color.White
        override val cardRadius = 0f
        init {
            index(emptyList(), emptyList(), if (worldPictures) floatArrayOf(20f, 20f, 120f, 80f, 1120f, 20f, 1220f, 80f)
                else floatArrayOf(20f, 20f, 120f, 80f))
            if (worldPictures) remap(intArrayOf(-1, -1))
            level = if (worldPictures) 2 else 0
        }
        fun draw(scope: DrawScope) = with(scope) { frame(view, Size(180f, 120f), 1f, elapsed = 500.0) }
        fun drain(): Boolean { var found = false; while (signal.tryReceive().isSuccess) found = true; return found }
        fun repaint(color: Color) { tone = color; dirty.fill(true) }
        override fun face(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float) {
            faces++
            stroker.roundRect(x0, y0, x1, y1, 0f, tolerance)
            stroker.fill(solid, fringe, tone.toArgb(), minOf(x1 - x0, y1 - y0))
        }
        override fun pen(i: Int, pen: SurfaceGraphPen) = false
        override fun body(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float) {}
        override fun current(i: Int, slot: Int) = !worldPictures || layers[i * 2 + slot] != null
        override fun record(i: Int, slot: Int, deadline: TimeSource.Monotonic.ValueTimeMark?) {
            check(worldPictures) { "Overview must not record detail" }
            if (deadline != null) return // This fixture has no spare budget for recording.
            detailRecords += i
            tile(i, slot, 20.0 + 1100 * i, 20.0, 100.0, 60.0) { _, _ -> drawRect(if (i == 0) Color.Red else Color.Blue) }
        }
        override fun DrawScope.placeholder(i: Int, slot: Int) {}
        override fun DrawScope.warm(step: Int) = error("This fixture has no optional warmups")
    }
}
