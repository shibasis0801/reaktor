@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextStyle
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.Blueprint
import dev.shibasis.reaktor.blueprint.BlueprintCanvas
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.LocalBlueprintMapLabels
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSymbol
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BlueprintLayeredMarkerTest {
    @Test fun aSelectedCardControlDoesNotRestartTheMapMarkerBatchOnLayoutChange() = runBlocking<Unit>(Dispatchers.Swing) {
        val card = Card("target", 30.0, 30.0, 240.0, 180.0, emptyList(), 0)
        val layout = mutableStateOf(BlueprintLayout("controls", mapOf(card.id to card), emptyList(), emptyList(), 600.0, 400.0))
        val canvas = GraphCanvasState()
        val scene = ImageComposeScene(800, 600, coroutineContext = Dispatchers.Unconfined) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                BlueprintCanvas(layout.value, canvas, emptySet(), card.id,
                    cardLook = { BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, "Card", "", tag = "card-marker",
                        titleContent = { Text("Selected", Modifier.testTag("selected-control")) }) },
                    linkStyle = { Blueprint.link(Color.Blue, false, false) },
                    frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "") },
                    onCardClick = {}, onLinkClick = {}, onPaneClick = {}, modifier = Modifier.fillMaxSize(),
                    initialFit = { canvas.restore(Viewport(80.0, 80.0, 1.0)) }, mapLayers = true)
            }
        }
        var frame = 0L
        fun render() { Snapshot.sendApplyNotifications(); scene.render(++frame * 16_666_667L).close() }
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        fun control() = scene.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }
            .singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "selected-control" }
        try {
            repeat(24) { render(); delay(5) }
            assertNotNull(control())
            layout.value = layout.value.copy(cards = mapOf(card.id to card.copy(height = 210.0)))
            render()
            assertNotNull(control(), "A selected control remains mounted after a layout update")
        } finally { scene.close() }
    }

    @Test fun aLayeredCardMarkerFollowsTheCameraOnTheNextFrame() = runBlocking(Dispatchers.Swing) {
        val card = Card("target", 30.0, 30.0, 240.0, 180.0, emptyList(), 0)
        val layout = BlueprintLayout("markers", mapOf(card.id to card), emptyList(), emptyList(), 600.0, 400.0)
        val canvas = GraphCanvasState()
        val scene = ImageComposeScene(800, 600, coroutineContext = Dispatchers.Unconfined) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                BlueprintCanvas(layout, canvas, emptySet(), null,
                    cardLook = { BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, "Card", "", tag = "card-marker") },
                    linkStyle = { Blueprint.link(Color.Blue, false, false) },
                    frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "") },
                    onCardClick = {}, onLinkClick = {}, onPaneClick = {}, modifier = Modifier.fillMaxSize(),
                    initialFit = { canvas.restore(Viewport(80.0, 80.0, 1.0)) }, mapLayers = true)
            }
        }
        var frame = 0L
        fun render() { Snapshot.sendApplyNotifications(); scene.render(++frame * 16_666_667L).close() }
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        fun marker() = scene.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }
            .single { it.config.getOrNull(SemanticsProperties.TestTag) == "card-marker" }.boundsInRoot
        try {
            repeat(24) { render(); delay(5) }
            val before = marker()
            val view = canvas.viewport()
            canvas.restore(view.copy(x = view.x + 100.0))
            render()
            assertEquals(before.left + 100f, marker().left, 1f)
        } finally { scene.close() }
    }

    @Test fun aQuickReturnFindsEveryMarkerPlacedAndRebuildsNone() = runBlocking(Dispatchers.Swing) {
        HiddenMarkers().use { map ->
            map.settle()
            val placed = map.markers()
            val composed = map.composed
            assertTrue(placed.size > MapMarkerBatch * 2, "${placed.size} markers never needed a batched placement")
            map.show(false)
            map.advanceClock(Grace / 2)
            map.show(true)
            assertEquals(placed, map.markers(), "A quick return laid its markers out again")
            assertEquals(composed, map.composed, "Equal looks composed marker content again across a hide and show")
        }
    }

    @Test fun afterTheGraceTheMarkersLeaveAndAShowPlacesThemInBatchesAgain() = runBlocking(Dispatchers.Swing) {
        HiddenMarkers().use { map ->
            map.settle()
            val total = map.markers().size
            map.show(false)
            map.advanceClock(Grace + 1)
            assertEquals(0, map.markers().size, "Hidden markers outlived the grace")
            map.show(true)
            val first = map.markers().size
            assertTrue(first in 1 until total, "A show after the grace placed $first of $total markers at once")
            map.settle()
            assertEquals(total, map.markers().size)
        }
    }

    @Test fun aCameraMoveWhileHiddenNeitherReselectsNorRecomposesMarkers() = runBlocking(Dispatchers.Swing) {
        HiddenMarkers().use { map ->
            map.settle()
            val composed = map.composed
            val placed = map.markers()
            map.show(false)
            canvasMoves(map)
            repeat(8) { map.frame() }
            assertEquals(placed, map.markers(), "A hidden map reselected its markers for a camera move")
            assertEquals(composed, map.composed, "Marker content was composed while hidden")
            map.show(true)
            map.settle()
            assertTrue(map.markers() != placed, "The camera move never reached the markers once shown")
        }
    }

    @Test fun aLayoutThatShrinksOrIsReplacedWhileHiddenIsShownAsItIsNow() = runBlocking(Dispatchers.Swing) {
        HiddenMarkers(labelled = true).use { map ->
            map.settle()
            map.show(false)
            map.layout.value = map.layout.value.let { whole ->
                val kept = whole.cards.values.filter { it.id == "hook" || it.x < Columns / 2 * 80.0 }
                whole.copy(cards = kept.associateBy { it.id }, frames = whole.frames.take(1),
                    cardOf = kept.associate { it.id to it.id })
            }
            repeat(4) { map.frame() }
            assertEquals(emptyList(), map.markers(), "Markers kept positions for a layout that changed while hidden")
            map.layout.value = map.layout.value.let { shrunk ->
                val renamed = shrunk.cards.values.map { if (it.id == "hook") it else it.copy(id = "next-" + it.id) }
                shrunk.copy(cards = renamed.associateBy { it.id }, cardOf = renamed.associate { it.id to it.id })
            }
            repeat(4) { map.frame() }
            map.show(true)
            map.settle()
            assertEquals(map.layout.value.cards.keys.map { "marker:$it" }.toSet(), map.markerTags())
            assertTrue(map.labels().all { it == "label:frame-0" }, "Labels of removed frames: ${map.labels()}")
        }
    }

    @Test fun aRenameAndAZoomWhileHiddenAreShownOnReturn() = runBlocking(Dispatchers.Swing) {
        HiddenMarkers().use { map ->
            map.settle()
            val composed = map.composed
            map.show(false)
            map.renamed.value = true
            map.canvas.restore(Viewport(0.0, -200.0, 1.2))
            repeat(8) { map.frame() }
            map.show(true)
            map.settle()
            assertTrue(map.composed > composed, "The rename never reached the marker once shown")
            assertTrue("marker:hook" in map.markerTags(), "The zoomed map lost the renamed card")
        }
    }

    /** Pans everything out of view without a zoom change, so the caller's own detail level stays as it was. */
    private fun canvasMoves(map: HiddenMarkers) = map.canvas.restore(Viewport(-4_000.0, -3_000.0, 1.0))

    private companion object {
        /** GraphMarkers keeps hidden markers for GraphView's HiddenTrimDelayMillis. */
        const val Grace = 10_000L
        const val Columns = 10
    }
}

/** A map whose markers are placed in batches, hidden and shown on a virtual clock; [labelled] adds labelled frames. */
private class HiddenMarkers(labelled: Boolean = false) : AutoCloseable {
    private val scheduler = TestCoroutineScheduler()
    private val visible = mutableStateOf(true)
    val renamed = mutableStateOf(false)
    val canvas = GraphCanvasState()
    var composed = 0
        private set
    private val first: @Composable (TextStyle) -> Unit = { SideEffect { composed++ } }
    private val second: @Composable (TextStyle) -> Unit = { SideEffect { composed++ } }
    private val cards = List(Cards) { index ->
        Card("card-$index", 30.0 + index % Columns * 80.0, 30.0 + index / Columns * 70.0, 60.0, 40.0, emptyList(), 0)
    } + Card("hook", 30.0, 520.0, 140.0, 60.0, emptyList(), 0)
    private val frames = if (!labelled) emptyList() else List(Frames) { index ->
        Frame("frame-$index", "Frame $index", 10.0 + index * 270.0, 10.0, 260.0, 490.0, emptySet(), emptyList(), false)
    }
    val layout = mutableStateOf(BlueprintLayout("hidden", cards.associateBy { it.id }, frames, emptyList(), 860.0, 600.0))
    private var frame = 0L
    private val scene = ImageComposeScene(900, 660, coroutineContext = StandardTestDispatcher(scheduler)) {
        CompositionLocalProvider(LocalBlueprintVisible provides visible.value, LocalBlueprintMapLabels provides labelled) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                BlueprintCanvas(layout.value, canvas, emptySet(), null,
                    cardLook = { card ->
                        val title = if (card.id != "hook") null else if (renamed.value) second else first
                        BlueprintCardLook(
                            Color.Blue, SurfaceGraphSymbol, "Card", "", tag = "marker:${card.id}", titleContent = title,
                        )
                    },
                    linkStyle = { Blueprint.link(Color.Blue, false, false) },
                    frameLook = { frame ->
                        BlueprintFrameLook(SurfaceGraphSymbol, "", titleContent = { Said("label:${frame.key}") })
                    },
                    onCardClick = {}, onLinkClick = {}, onPaneClick = {}, modifier = Modifier.fillMaxSize(),
                    initialFit = { canvas.restore(Viewport(0.0, 0.0, 1.0)) }, mapLayers = true)
            }
        }
    }

    fun frame() {
        scheduler.advanceTimeBy(FrameMillis)
        scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        scene.render(++frame * FrameMillis * 1_000_000L).close()
        scheduler.runCurrent()
    }

    fun settle() {
        var last = -1
        var still = 0
        repeat(MaxFrames) {
            frame()
            val count = markers().size
            still = if (count == last) still + 1 else 0
            last = count
            if (still == StillFrames) return
        }
    }

    fun show(shown: Boolean) {
        visible.value = shown
        frame()
    }

    fun advanceClock(millis: Long) {
        scheduler.advanceTimeBy(millis)
        scheduler.runCurrent()
        frame()
    }

    /** The semantics ids of the card markers on screen, so a rebuilt marker shows up as a new id. */
    fun markers(): List<Int> = tagged("marker:").map { it.id }.sorted()

    fun markerTags(): Set<String> =
        tagged("marker:").mapNotNullTo(HashSet()) { it.config.getOrNull(SemanticsProperties.TestTag) }

    /** The frame labels composed now, by the text each one says. */
    fun labels(): List<String> = nodes().mapNotNull { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }?.takeIf { it.startsWith("label:") }
    }.sorted()

    override fun close() = scene.close()

    private fun tagged(prefix: String) = nodes().filter {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    private fun nodes() = scene.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    private companion object {
        const val Cards = 48
        const val Columns = 10
        const val Frames = 3
        const val FrameMillis = 16L
        const val MaxFrames = 240
        const val StillFrames = 8
    }
}
