@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.product.scene

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.product.SubgraphEditor
import dev.shibasis.reaktor.blueprint.product.SubgraphEditorState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphAppearance
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphCanvas
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorer
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphExplorerState
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphGroup
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphLink
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphNode
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphRow
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.selection.SearchEdge
import dev.shibasis.reaktor.graph.selection.SearchGraph
import dev.shibasis.reaktor.graph.selection.SearchNode
import dev.shibasis.reaktor.graph.selection.Subgraph
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProductSceneRetentionTest {

    private val palette = SurfaceGraphAppearance(
        canvas = Color.White,
        card = Color(0xFFF6F6F6),
        text = Color.Black,
        muted = Color.Gray,
        line = Color.LightGray,
        selected = Color(0xFF2563EB),
    )

    @Test
    fun subgraphEditorListsViewsImmediatelyAndRetainsDraftAcrossRemount() = runBlocking(Dispatchers.Swing) {
        val graph = SearchGraph(
            id = "sample-graph",
            revision = "rev-1",
            nodes = listOf(
                SearchNode("n1", "Router", "service"),
                SearchNode("n2", "Store", "store"),
            ),
            edges = listOf(SearchEdge("e1", "n1", "n2", "wire", "reads")),
        )
        val saved = Subgraph(
            id = "sg-saved",
            title = "Core flow",
            intent = "Saved overview",
            graphId = graph.id,
            sourceRevision = graph.revision,
            nodes = listOf("n1", "n2"),
            edges = listOf("e1"),
            status = "saved",
            revision = 2,
        )
        val draft = Subgraph(
            id = "sg-draft",
            title = "Work in progress",
            intent = "Draft view",
            graphId = graph.id,
            sourceRevision = graph.revision,
            nodes = listOf("n1"),
            edges = emptyList(),
            status = "draft",
            revision = 1,
        )
        val editorState = SubgraphEditorState(graph.id)
        var mounted by mutableStateOf(true)
        val scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Swing) {
            MachineSignalSurface(
                MachineSignalVariant.Editor,
                MachineSignalDensity.Compact,
                mode = MachineSignalMode.Light,
            ) {
                if (mounted) {
                    SubgraphEditor(
                        graph = graph,
                        documents = listOf(saved, draft),
                        appearance = palette,
                        newId = { "sg-new" },
                        put = { _, _ -> },
                        modifier = Modifier.fillMaxSize(),
                        editorState = editorState,
                    )
                }
            }
        }
        var frame = 0L
        suspend fun pump() {
            Snapshot.sendApplyNotifications()
            scene.render(++frame * 16_666_667L).close()
            delay(16)
        }
        try {
            repeat(6) { pump() }
            val tags = allTags(scene)
            assertTrue("subgraph-landing-views" in tags, "Saved and draft views should list immediately on landing")
            assertTrue("subgraph-landing-item-sg-saved" in tags)
            assertTrue("subgraph-landing-item-sg-draft" in tags)
            val openDraft = assertNotNull(findByTag(scene, "subgraph-landing-item-sg-draft"))
            openDraft.config[SemanticsActions.OnClick].action!!.invoke()
            withTimeout(10_000) {
                while ("subgraph-node:n1" !in allTags(scene)) pump()
            }
            editorState.name.setTextAndPlaceCursorAtEnd("Edited draft title")
            mounted = false
            repeat(3) { pump() }
            mounted = true
            repeat(10) { pump() }
            assertEquals("sg-draft", editorState.draft?.id)
            assertEquals("Edited draft title", editorState.name.text.toString())
            assertTrue("subgraph-node:n1" in allTags(scene), "Retained draft should render immediately after remount")
        } finally {
            scene.close()
        }
    }

    @Test
    fun surfaceGraphCanvasRetainsCommittedSceneAcrossNodeUpdates() = runBlocking(Dispatchers.Swing) {
        var nodes by mutableStateOf(
            listOf(
                SurfaceGraphNode("a", "Alpha", "Service", "core"),
                SurfaceGraphNode("b", "Beta", "Store", "core"),
            ),
        )
        val links = listOf(SurfaceGraphLink("l1", "a", "b", "reads"))
        val scene = ImageComposeScene(960, 640, Density(1f), coroutineContext = Dispatchers.Swing) {
            SurfaceGraphCanvas(
                nodes = nodes,
                links = links,
                selectedId = null,
                appearance = palette,
                onSelect = {},
                modifier = Modifier.fillMaxSize(),
                sceneKey = "retained",
            )
        }
        var frame = 0L
        suspend fun pump() {
            Snapshot.sendApplyNotifications()
            scene.render(++frame * 16_666_667L).close()
            delay(16)
        }
        try {
            withTimeout(10_000) {
                while ("surface-card:a" !in allTags(scene)) pump()
            }
            nodes = nodes + SurfaceGraphNode("c", "Gamma", "Worker", "core")
            var committed = false
            withTimeout(10_000) {
                while (!committed) {
                    pump()
                    val tags = allTags(scene)
                    assertTrue("surface-card:a" in tags, "Previous committed scene disappeared during relayout")
                    committed = "surface-card:c" in tags
                }
            }
            assertTrue(committed)
        } finally {
            scene.close()
        }
    }

    @Test
    fun surfaceGraphDeclaredExplorerKeepsLayoutAndCameraAcrossOverlayChanges() = runBlocking(Dispatchers.Swing) {
        val nodes = listOf(
            SurfaceGraphNode("s1", "Source", "Module", "area", rows = listOf(SurfaceGraphRow("r1", "Out", "out"))),
            SurfaceGraphNode("s2", "Target", "Module", "area", rows = listOf(SurfaceGraphRow("r2", "In", "in"))),
        )
        val c1 = Card(
            "s1", 60.0, 100.0, 320.0, 140.0,
            listOf(Pin("out", "Value", true, 64.0, PortWiring.Connected, "r1")), 0,
        )
        val c2 = Card(
            "s2", 500.0, 100.0, 320.0, 140.0,
            listOf(Pin("in", "Value", false, 64.0, PortWiring.Connected, "r2")), 0,
        )
        val layout = BlueprintLayout(
            "declared-key",
            linkedMapOf(c1.id to c1, c2.id to c2),
            listOf(Frame("area", "Area", 20.0, 50.0, 840.0, 220.0, setOf("s1", "s2"), emptyList(), false)),
            listOf(
                Link(
                    "w1", "s1", "s2", "out", "in", LinkKind.Wire,
                    listOf("w1"), listOf(380.0 to 164.0, 500.0 to 164.0),
                ),
            ),
            880.0,
            300.0,
        )
        val state = SurfaceGraphExplorerState()
        var selected by mutableStateOf<String?>(null)
        var highlighted by mutableStateOf(emptySet<String>())
        val scene = ImageComposeScene(1200, 800, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MachineSignalSurface(
                MachineSignalVariant.Editor,
                MachineSignalDensity.Compact,
                mode = MachineSignalMode.Light,
            ) {
                SurfaceGraphExplorer(
                    nodes = nodes,
                    links = listOf(SurfaceGraphLink("w1", "r1", "r2")),
                    selectedId = selected,
                    appearance = palette,
                    state = state,
                    onSelect = { selected = it },
                    modifier = Modifier.fillMaxSize(),
                    layout = layout,
                    highlighted = highlighted,
                    key = "declared-scene",
                    groups = listOf(SurfaceGraphGroup("area", "Area")),
                )
            }
        }
        var frame = 0L
        suspend fun pump() {
            Snapshot.sendApplyNotifications()
            scene.render(++frame * 16_666_667L).close()
            delay(8)
        }
        try {
            repeat(12) { pump() }
            state.restore(-120.0, -80.0, 1.35)
            repeat(6) { pump() }
            val camera = state.viewport()
            selected = "s1"
            highlighted = setOf("s1", "s2")
            repeat(8) {
                pump()
                assertEquals(listOf(c1, c2), state.cards)
                assertEquals(camera, state.viewport())
            }
        } finally {
            scene.close()
        }
    }

    private fun allNodes(scene: ImageComposeScene): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return scene.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }
    }

    private fun allTags(scene: ImageComposeScene): Set<String> =
        allNodes(scene).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet()

    private fun findByTag(scene: ImageComposeScene, tag: String): SemanticsNode? =
        allNodes(scene).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
}
