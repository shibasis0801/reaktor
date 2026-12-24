@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.camera

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.shibasis.reaktor.blueprint.BlueprintBench
import dev.shibasis.reaktor.blueprint.BlueprintCanvas
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.ExternalBlueprintCamera
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.PinRef
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.finishPinReveal
import dev.shibasis.reaktor.graph.core.PortWiring
import kotlinx.coroutines.Dispatchers
import java.awt.EventQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CameraOwnershipTest {
    @Test
    fun aRowWithoutTextMetricsStillRevealsExactlyOnceAndResizePreservesTheManualCentre() {
        val canvas = GraphCanvasState()
        canvas.resize(IntSize(800, 500), IntSize(800, 500))
        val pin = Pin("open", "Route", true, 70.0, PortWiring.Unused)
        val card = Card("one", 1900.0, 800.0, 240.0, 110.0, listOf(pin), 0)
        canvas.extent = listOf(card)
        val request = PinRef(card.id, pin.key, true)
        canvas.reveal(card.x, card.y, card.width, card.height, request)
        assertEquals(request, canvas.pinRequest)
        canvas.finishPinReveal(request)
        assertNull(canvas.pinRequest)
        val seen = assertNotNull(canvas.seen())
        assertEquals(card.x + card.width / 2, seen.x + seen.width / 2, 0.001)
        assertEquals(card.y + pin.y, seen.y + seen.height / 2, 0.001)
        canvas.pan(20.0, 10.0)
        val manual = canvas.viewport()
        canvas.finishPinReveal(request)
        canvas.resize(IntSize(700, 500), IntSize(800, 500))
        assertEquals(manual, canvas.viewport())
        val before = assertNotNull(canvas.seen())
        canvas.resize(IntSize(1000, 600), IntSize(1100, 600))
        val after = assertNotNull(canvas.seen())
        assertEquals(before.x + before.width / 2, after.x + after.width / 2, 0.001)
        assertEquals(before.y + before.height / 2, after.y + after.height / 2, 0.001)
        assertEquals(manual.zoom, canvas.zoom)
    }

    @Test
    fun fitsFollowCanvasAndUntouchedGeometryButNeverOverrideManualOrExternalPlacement() {
        val card = Card("one", 200.0, 100.0, 240.0, 110.0, emptyList(), 0)
        var layout by mutableStateOf(
            BlueprintLayout("a", mapOf(card.id to card), emptyList(), emptyList(), 600.0, 500.0),
        )
        var canvas by mutableStateOf(GraphCanvasState())
        var external by mutableStateOf(false)
        var fits = 0
        lateinit var scene: ImageComposeScene
        EventQueue.invokeAndWait {
            scene = ImageComposeScene(800, 500, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                BlueprintCanvas(
                    layout, canvas, emptySet(), null,
                    linkStyle = { LinkStyle(Color.Blue) },
                    frameLook = { BlueprintFrameLook(BlueprintBench.icon, "Group") },
                    cardLook = { BlueprintCardLook(Color.Blue, BlueprintBench.icon, it.id, "Node") },
                    onCardClick = {}, onLinkClick = {}, onPaneClick = {},
                    fitScene = if (external) ExternalBlueprintCamera else layout,
                    initialFit = {
                        fits++
                        canvas.fit(layout.cards.values.toList())
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        var time = 0L
        fun paint() = EventQueue.invokeAndWait {
            repeat(6) {
                Snapshot.sendApplyNotifications()
                time += 16_666_667L
                scene.render(time).close()
            }
        }
        try {
            paint()
            assertEquals(1, fits)
            layout = layout.copy(key = "b")
            paint()
            assertEquals(2, fits)
            canvas.restore(83.0, -17.0, 1.25)
            val manual = canvas.viewport()
            layout = layout.copy(key = "c")
            paint()
            layout = layout.copy(key = "d")
            paint()
            assertEquals(manual, canvas.viewport())
            assertEquals(2, fits)

            val old = PinRef("missing", "old")
            val latest = PinRef("one", "absent")
            canvas.reveal(0.0, 0.0, 1.0, 1.0, old)
            canvas.reveal(0.0, 0.0, 1.0, 1.0, latest)
            canvas.finishPinReveal(old)
            assertEquals(latest, canvas.pinRequest)
            paint()
            assertNull(canvas.pinRequest)
            assertEquals(manual, canvas.viewport())

            canvas = GraphCanvasState()
            paint()
            assertNotNull(canvas.seen())
            assertEquals(3, fits)
            external = true
            canvas = GraphCanvasState()
            paint()
            assertNotNull(canvas.seen())
            assertEquals(3, fits)
        } finally {
            EventQueue.invokeAndWait { scene.close() }
        }
    }
}
