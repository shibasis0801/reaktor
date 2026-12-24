@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import dev.shibasis.reaktor.blueprint.canvas.BlueprintPainter
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSymbol
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import java.lang.Runnable
import javax.swing.SwingUtilities
import kotlin.jvm.internal.CallableReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers

class BlueprintProseTitleTest {
    private val card = Card(
        "task", 20.0, 20.0, 272.0, 124.0,
        listOf(
            Pin("before", "after", false, 55.0, PortWiring.Connected),
            Pin("after", "after", true, 55.0, PortWiring.Connected),
        ),
        0,
    )
    private val look = BlueprintCardLook(
        Color.Blue,
        SurfaceGraphSymbol,
        "Collect the benchmark data and check it for leaks",
        "Nobody yet",
        face = BlueprintFace.Prose,
        eyebrow = "Task",
    )

    @Test
    fun aPinThatPrintsNothingLeavesItsRowToTheTitle() {
        val title = assertNotNull(title(look), "The title has room")
        assertEquals(2, title.lineCount)
        assertTrue(!title.hasVisualOverflow)
        val printed = look.copy(pins = card.pins.map { BlueprintPinLook(Color.Blue, "Waits on", Color.White, true) })
        assertTrue((title(printed)?.size?.height ?: 0) < title.size.height, "A printed row keeps its place")
    }

    private fun title(look: BlueprintCardLook): TextLayoutResult? {
        val layout = BlueprintLayout("title", mapOf(card.id to card), emptyList(), emptyList(), 320.0, 180.0)
        val canvas = GraphCanvasState(.01..4.0)
        var found: TextLayoutResult? = null
        SwingUtilities.invokeAndWait(Runnable {
            ImageComposeScene(600, 400, Density(1f), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                    BlueprintCanvas(
                        layout, canvas, emptySet(), null, { Blueprint.link(Color.Blue, false, false) },
                        { BlueprintFrameLook(SurfaceGraphSymbol, "") }, { look }, {}, {}, {}, Modifier.fillMaxSize(),
                    )
                }
            }.use { scene ->
                repeat(12) {
                    Snapshot.sendApplyNotifications()
                    scene.render(it * 16_666_667L).close()
                }
                val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
                val fit = painter.javaClass.declaredMethods.single { it.name == "proseTitle" && it.parameterCount == 4 }
                fit.isAccessible = true
                found = fit.invoke(painter, card, look, 243f, card.height.toFloat()) as TextLayoutResult?
            }
        })
        return found
    }
}
