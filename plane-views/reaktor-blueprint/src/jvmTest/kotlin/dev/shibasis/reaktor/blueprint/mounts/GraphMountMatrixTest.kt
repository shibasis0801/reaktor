package dev.shibasis.reaktor.blueprint.mounts

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.BlueprintBench
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintGraph
import dev.shibasis.reaktor.blueprint.CardFaceProvider
import dev.shibasis.reaktor.blueprint.FrameFaceProvider
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.editor.GraphEditor
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphCanvas
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorer
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorerState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSimple
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphMountMatrixTest {
    private val layout = GraphFixtures.fifty()
    private val nodes = GraphFixtures.nodes(layout)
    private val links = GraphFixtures.links(layout)

    private class Mount(
        val name: String,
        val reads: Boolean,
        val canvas: GraphCanvasState?,
        val content: @Composable (Modifier) -> Unit,
    )

    private fun look(id: String) = BlueprintCardLook(Color.Blue, BlueprintBench.icon, id, "Card")

    private fun editor(): GraphEditor =
        SurfaceGraphSimple(nodes, links, GraphFixtures.appearance, initialLayout = layout).editor

    private fun mounts(): List<Mount> {
        val looks = GraphCanvasState()
        val faces = GraphCanvasState()
        val reading = GraphCanvasState()
        val editing = GraphCanvasState()
        val explorer = SurfaceGraphExplorerState()
        val readEditor = editor()
        val editEditor = editor()
        return listOf(
            Mount("layout with looks", reads = true, looks) { modifier ->
                BlueprintGraph(layout, looks, emptySet(), null, linkStyle = { LinkStyle(Color.Blue) },
                    frameLook = { BlueprintFrameLook(BlueprintBench.icon, "Chain") }, cardLook = { look(it.id) },
                    onCardClick = {}, onLinkClick = {}, onPaneClick = {}, modifier = modifier, focusable = true)
            },
            Mount("layout with face providers", reads = true, faces) { modifier ->
                BlueprintGraph(layout, faces, emptySet(), null, linkStyle = { LinkStyle(Color.Blue) },
                    frameFaceProvider = FrameFaceProvider { BlueprintFrameLook(BlueprintBench.icon, "Chain") },
                    cardFaceProvider = CardFaceProvider { look(it.id) }, lookRev = 0L,
                    onCardClick = {}, onLinkClick = {}, onPaneClick = {}, modifier = modifier, focusable = true)
            },
            Mount("editor shown read-only", reads = true, reading) { modifier ->
                BlueprintGraph(readEditor, reading, cardLook = { look(it.id) },
                    groupLook = { BlueprintFrameLook(BlueprintBench.icon, "Chain") },
                    linkStyle = { LinkStyle(Color.Blue) }, linkLabel = { null }, modifier = modifier, editable = false)
            },
            Mount("editor editing", reads = false, editing) { modifier ->
                BlueprintGraph(editEditor, editing, cardLook = { look(it.id) },
                    groupLook = { BlueprintFrameLook(BlueprintBench.icon, "Chain") },
                    linkStyle = { LinkStyle(Color.Blue) }, linkLabel = { null }, modifier = modifier)
            },
            Mount("explorer over a declared layout", reads = true, explorer) { modifier ->
                SurfaceGraphExplorer(nodes, links, null, GraphFixtures.appearance, explorer, {}, modifier,
                    layout = layout)
            },
            Mount("surface canvas", reads = false, canvas = null) { modifier ->
                SurfaceGraphCanvas(nodes, links, null, GraphFixtures.appearance, {}, modifier, sceneKey = "matrix")
            },
        )
    }

    @Test fun everyDesktopMountPaintsResizesOffersItsKeysAndLetsGo() = runBlocking(Dispatchers.Swing) {
        for (mount in mounts()) {
            var width by mutableStateOf(1000)
            var shown by mutableStateOf(true)
            val rig = MountRig(1000, 700) {
                if (shown) Box(Modifier.size(width.dp, 700.dp)) { mount.content(remember { Modifier.fillMaxSize() }) }
            }
            try {
                rig.until("${mount.name}: must lay out at the window size") {
                    mount.canvas?.let { it.flow.canvasSize.width == 1000 && it.extent.isNotEmpty() } ?: true
                }
                rig.frames(30)
                assertTrue(rig.distinctColours() > 2, "${mount.name}: must paint the graph, not a blank pane")
                val actions = rig.actions()
                assertTrue("Frame everything" in actions, "${mount.name}: the canvas keys reach assistive technology")
                assertEquals(mount.reads, "Next card downstream" in actions, "${mount.name}: graph keys only to read")
                assertEquals(mount.reads, "Fit the graph" in actions, "${mount.name}: F fits exactly in read mode")

                width = 640
                rig.until("${mount.name}: must follow a resize") {
                    mount.canvas?.let { it.flow.canvasSize.width == 640 } ?: true
                }
                rig.frames(10)
                assertTrue(rig.distinctColours() > 2, "${mount.name}: must still paint after a resize")

                shown = false
                rig.frames(5)
                mount.canvas?.let { assertTrue(it.extent.isEmpty(), "${mount.name}: leaving must release the canvas") }
                assertFalse("Next card downstream" in rig.actions(), "${mount.name}: no keys outlive the mount")
            } finally {
                rig.close()
            }
        }
    }
}
