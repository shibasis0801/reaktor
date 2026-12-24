@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphAppearance
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorer
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorerState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphNode
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSimple
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing

class HostControlsTest {
    private val appearance =
        SurfaceGraphAppearance(Color.Black, Color.DarkGray, Color.White, Color.Gray, Color.Gray, Color.Cyan)
    private val nodes = listOf(SurfaceGraphNode("task", "Task", "Nobody yet"))

    @Test
    fun anEditorBringsItsOwnControlsUnlessItsHostHasThem() {
        val own = tags(embedded = true)
        assertTrue(own.containsAll(Controls), "$own")
        assertEquals(emptySet(), tags(embedded = false).intersect(Controls))
    }

    private fun tags(embedded: Boolean): Set<String> = runBlocking(Dispatchers.Swing) {
        val editor = SurfaceGraphSimple(nodes, emptyList(), appearance).editor
        val state = SurfaceGraphExplorerState()
        ImageComposeScene(900, 600, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            SurfaceGraphExplorer(
                nodes, emptyList(), null, appearance, state, {}, Modifier.fillMaxSize(),
                editor = editor, showEmbeddedControls = embedded,
            )
        }.use { scene ->
            repeat(16) {
                Snapshot.sendApplyNotifications()
                scene.render(it * 16_666_667L).close()
                delay(4)
            }
            scene.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }
                .mapNotNullTo(HashSet()) { it.config.getOrNull(SemanticsProperties.TestTag) }
        }
    }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    private companion object {
        val Controls = setOf("graph-editor-toggle-minimap", "graph-editor-toggle-legend")
    }
}
