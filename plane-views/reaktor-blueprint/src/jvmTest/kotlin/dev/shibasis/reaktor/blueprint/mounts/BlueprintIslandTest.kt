package dev.shibasis.reaktor.blueprint.mounts

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.BlueprintBench
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintGraph
import dev.shibasis.reaktor.blueprint.canvas.BlueprintPainter
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.editor.GraphEditor
import dev.shibasis.reaktor.blueprint.editor.Placement
import dev.shibasis.reaktor.blueprint.kanban.BlueprintKanban
import dev.shibasis.reaktor.blueprint.kanban.BlueprintKanbanState
import dev.shibasis.reaktor.blueprint.kanban.KanbanLane
import dev.shibasis.reaktor.blueprint.kanban.KanbanProjection
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlin.jvm.internal.CallableReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlueprintIslandTest {
    @Test
    fun graphIslandExposesIdentityAndReleasesPainterDeterministicallyAcrossEpochs() = runBlocking(Dispatchers.Swing) {
        val layout = GraphFixtures.fifty()
        val canvas = GraphCanvasState(.002..16.0)
        var epoch by mutableLongStateOf(1L)
        var mounted by mutableStateOf(true)
        val rig = MountRig(800, 500) {
            if (mounted) {
                BlueprintGraph(
                    layout = layout,
                    canvas = canvas,
                    highlight = emptySet(),
                    selected = null,
                    linkStyle = { LinkStyle(Color.Blue) },
                    frameLook = { BlueprintFrameLook(BlueprintBench.icon, "Chain") },
                    cardLook = { card -> BlueprintCardLook(Color.Blue, BlueprintBench.icon, card.id, "Card") },
                    onCardClick = {},
                    onLinkClick = {},
                    onPaneClick = {},
                    focusable = true,
                    epoch = epoch,
                )
            }
        }
        try {
            rig.frames(4)
            val ids = rig.nodes().mapNotNull { it.config.getOrNull(ReaktorElementIdKey) }
            assertTrue("blueprint-graph" in ids, "Expected blueprint-graph island identity, got $ids")

            val firstPainter = assertNotNull(activePainter(canvas))
            assertEquals(0L, firstPainter.stats.releasedViews)

            epoch = 2L
            rig.frames(4)
            val secondPainter = assertNotNull(activePainter(canvas))
            assertNotSame(firstPainter, secondPainter)
            assertEquals(1L, firstPainter.stats.releasedViews)
            assertEquals(0L, secondPainter.stats.releasedViews)

            mounted = false
            rig.frames(4)
            assertEquals(1L, secondPainter.stats.releasedViews)
        } finally {
            rig.close()
        }
    }

    @Test
    fun kanbanIslandSupportsEscapeHatchIdentityAndEpochDragTeardown() = runBlocking(Dispatchers.Swing) {
        val lanes = listOf(KanbanLane("Todo", "To do"), KanbanLane("Done", "Done"))
        val task = NodeShape("task-0", "board", "Ship island", "Task", NodeKind.Node, attributes = mapOf("status" to "Todo"))
        val editor = GraphEditor(GraphShape(listOf(ScopeShape("board", "Board")), listOf(task), emptyList(), emptyList()), Placement())
        val projection = KanbanProjection.from(editor.shape, lanes, { it.attributes["status"] })
        val kanbanState = BlueprintKanbanState()
        var epoch by mutableLongStateOf(1L)
        var beforeFocused by mutableStateOf(false)
        var afterFocused by mutableStateOf(false)
        val rig = MountRig(800, 500) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.size(24.dp).onFocusChanged { beforeFocused = it.isFocused }.focusable())
                    BlueprintKanban(
                        source = "board",
                        projection = projection,
                        editor = editor,
                        cardLook = { node -> BlueprintCardLook(Color.Blue, BlueprintBench.icon, node.label, "Task") },
                        modifier = Modifier.fillMaxWidth().height(380.dp),
                        state = kanbanState,
                        epoch = epoch,
                    )
                    Box(Modifier.size(24.dp).onFocusChanged { afterFocused = it.isFocused }.focusable())
                }
            }
        }
        try {
            rig.frames(4)
            val ids = rig.nodes().mapNotNull { it.config.getOrNull(ReaktorElementIdKey) }
            assertTrue("blueprint-kanban" in ids, "Expected blueprint-kanban island identity, got $ids")

            val card = rig.nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "kanban-card-task-0" }
            assertTrue(card.config[SemanticsActions.OnClick].action!!.invoke())
            rig.frames(2)

            kanbanState.begin("board", "task-0", Offset(40f, 40f))
            assertNotNull(kanbanState.drag)
            epoch = 2L
            rig.frames(4)
            assertNull(kanbanState.drag, "Epoch bump must deterministically cancel active drag lease")

            val refreshedCard = rig.nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "kanban-card-task-0" }
            assertTrue(refreshedCard.config[SemanticsActions.OnClick].action!!.invoke())
            rig.frames(2)
            assertFalse(beforeFocused)
            assertFalse(afterFocused)
            rig.key(Key.Escape)
            rig.frames(2)
            rig.key(Key.Tab, shift = true)
            rig.frames(2)
            assertTrue(beforeFocused, "Escape then Shift+Tab must leave the kanban island")
        } finally {
            rig.close()
        }
    }

    private fun activePainter(canvas: GraphCanvasState): BlueprintPainter? =
        (canvas.reading as? CallableReference)?.boundReceiver as? BlueprintPainter
}
