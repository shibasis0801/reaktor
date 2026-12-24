@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toComposeImageBitmap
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

class BlueprintIdleStabilityTest {
    @Test
    fun overBudgetAndOversizePicturesSettleWithoutMissingFaces() {
        val layer = 165L * 105 * 4
        for (capacity in listOf(1L, layer * 4, layer * 8)) verifyScene(capacity, 8, 1.0)
    }

    @Test
    fun offscreenDemandNeverDisplacesTheEightVisibleFaces() = verifyScene(8L * 165 * 105 * 4, 80, 1.0)

    @Test
    fun oneSelectionAndOneBadgeHaveBoundedWork() = verifyScene(1_000_000L, 8, 1.0)

    @Test
    fun stationaryGraphHasZeroUnexpectedFrameMutations() = verifyScene(64L * 1024 * 1024, 1_721, .04, 2f)

    @Test
    fun visibleDemandLargerThanTheFrameBudgetIsSpreadAcrossFrames() =
        verifyScene(4_000_000L, 40, .46, columns = 8)

    private fun verifyScene(
        budget: Long, count: Int, zoom: Double, density: Float = 1f, columns: Int = if (zoom < .1) 48 else 4,
    ) {
        SwingUtilities.invokeAndWait {
            val cards = List(count) { index ->
                val pin = Pin("out", "Int", true, 74.0, PortWiring.Unused)
                Card("n$index", index % columns * 170.0 + 4, index / columns * 110.0 + 4, 160.0, 100.0, listOf(pin), 0)
            }
            val links = List(if (zoom < .1) 2_898 else 0) { i ->
                val from = cards[i % count]
                val to = cards[(i + 1 + i / count) % count]
                val points = listOf(from.x + from.width to from.y + 74, to.x to to.y + 74)
                Link("e$i", from.id, to.id, "out", null, LinkKind.Wire, emptyList(), points)
            }
            val layout = BlueprintLayout("scene", cards.associateBy { it.id }, emptyList(), links, 8200.0, 4100.0)
            val styles = links.map { Blueprint.link(Color.Blue, false, false) }
            val faces = cards.map {
                val pin = BlueprintPinLook(Color.Red, "Port", Color.Black, true)
                BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, it.id, "Stable", pins = listOf(pin))
            }
            val selected = mutableStateOf<String?>(null)
            val badge = mutableStateOf(false)
            val tick = mutableIntStateOf(0)
            val camera = Viewport(0.0, 0.0, zoom)
            lateinit var painter: BlueprintPainter
            val scene = ImageComposeScene(680, 220, Density(density), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    val graphics = LocalGraphicsContext.current
                    val resolver = LocalFontFamilyResolver.current
                    val direction = LocalLayoutDirection.current
                    val colors = MachineSignal.colors
                    painter = remember {
                        BlueprintPainter(
                            graphics, TextMeasurer(resolver, Density(1f), direction),
                            BlueprintType(FontFamily.Default, FontFamily.Monospace, TextStyle.Default),
                            colors, mapDetail = true, pictureBudgetBytes = budget,
                        )
                    }
                    val focused = selected.value
                    val looks = faces.mapIndexed { index, face ->
                        val on = cards[index].id == focused
                        val pins = face.pins.map { it?.copy(selected = on) }
                        val marks = if (index == 2 && badge.value) {
                            listOf(BlueprintMark("New", Color.Red, BlueprintMark.Kind.Badge))
                        } else emptyList()
                        face.copy(selected = on, pins = pins, marks = marks)
                    }
                    SideEffect {
                        painter.sync(layout, looks, emptyList(), emptyList(), styles, focused, emptySet(), emptyMap())
                    }
                    LaunchedEffect(painter) { painter.run() }
                    DisposableEffect(painter) { onDispose { painter.release() } }
                    Canvas(Modifier.fillMaxSize()) {
                        tick.intValue
                        painter.version.intValue
                        withTransform({ scale(density, density, Offset.Zero) }) {
                            painter.draw(this, camera, size / density, density, 0f, emptyList())
                        }
                    }
                }
            }
            try {
                val pixels = IntArray(680 * 220)
                var time = 0L
                var previousRecords = 0L
                fun frame(advance: Long = 16_666_667L, force: Boolean = true): IntArray {
                    if (force) tick.intValue++
                    Snapshot.sendApplyNotifications()
                    time += advance
                    return scene.render(time).use { image ->
                        val trace = painter.renderTrace
                        assertTrue(trace.pictureRecords - previousRecords in 0L..32L)
                        assertTrue(trace.residentBytes in 0L..budget)
                        previousRecords = trace.pictureRecords
                        pixels.also { image.toComposeImageBitmap().readPixels(it) }
                    }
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
                assertEquals(30, stable, "Renderer failed to converge at $budget bytes")
                val baseline = frame().copyOf()
                val revision = trace.sceneRevision
                val idle = trace.idleFrames
                assertTrue(baseline.any { it != baseline.first() })
                val version = trace.versionChanges
                val scheduled = trace.scheduledFrames
                val measured = trace.faceMeasurements
                val records = trace.pictureRecords
                val meshes = trace.meshRecords
                repeat(120) { assertTrue(frame().contentEquals(baseline), "Pixel drift on frame $it") }
                repeat(4) { assertTrue(frame(350_000_000L, false).contentEquals(baseline)) }
                assertEquals(revision, trace.sceneRevision)
                assertTrue(trace.idleFrames > idle)
                assertEquals(0L, trace.idleVersionChanges)
                assertEquals(version, trace.versionChanges)
                assertEquals(scheduled, trace.scheduledFrames)
                assertEquals(records, trace.pictureRecords)
                assertEquals(meshes, trace.meshRecords)
                assertEquals(measured, trace.faceMeasurements)
                assertFalse(trace.actionablePendingWork)
                assertEquals(0L, trace.visibleEvictions)
                assertEquals(0L, trace.placeholders)
                assertTrue(trace.residentBytes <= budget)
                if (zoom < .1) {
                    assertEquals(0L, trace.pictureDemand)
                    assertEquals(0L, records)
                    assertEquals(0L, measured)
                } else if (columns == 8) {
                    assertEquals(count.toLong(), measured)
                    assertEquals(count.toLong(), records)
                    assertTrue(records > 32L)
                } else {
                    assertEquals(8L, measured)
                    val capacity = budget / (165L * 105 * 4)
                    assertEquals(minOf(capacity, 8L), records)
                    if (capacity < 8L) {
                        assertTrue(trace.bypassedAdmissions > 0)
                        assertTrue(trace.directDraws > 0)
                    } else {
                        assertEquals(0L, trace.evictions)
                    }
                    selected.value = "n2"
                    repeat(4) { frame() }
                    assertFalse(frame().contentEquals(baseline))
                    assertEquals(measured, trace.faceMeasurements)
                    assertEquals(records, trace.pictureRecords)
                    val beforeBadge = frame().copyOf()
                    badge.value = true
                    repeat(4) { frame() }
                    val changed = frame()
                    var mutations = 0
                    for (pixel in changed.indices) {
                        if (changed[pixel] == beforeBadge[pixel]) continue
                        mutations++
                        assertTrue(pixel % 680 in 342..506 && pixel / 680 in 2..106, "Changed a different card")
                    }
                    assertTrue(mutations > 0)
                    assertEquals(measured + 1, trace.faceMeasurements)
                    assertTrue(trace.pictureRecords <= records + 1)
                }
            } finally {
                scene.close()
            }
        }
    }
}
