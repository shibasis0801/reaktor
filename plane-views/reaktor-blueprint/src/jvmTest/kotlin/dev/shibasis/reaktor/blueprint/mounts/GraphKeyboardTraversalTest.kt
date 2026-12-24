package dev.shibasis.reaktor.blueprint.mounts

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.BlueprintBench
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintGraph
import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.GraphHops
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.graph.C4Level
import dev.shibasis.reaktor.blueprint.graph.GraphLevelStep
import dev.shibasis.reaktor.blueprint.graph.LocalGraphLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphKeyboardTraversalTest {
    private val layout = GraphFixtures.fifty()
    private val cards = layout.cards.values.toList()
    private val canvas = GraphCanvasState(.002..16.0)

    private fun look(card: Card, selected: String?) =
        BlueprintCardLook(Color.Blue, BlueprintBench.icon, card.id, "Card", selected = selected == card.id)

    private fun landed() = canvas.aim == null && canvas.extent.isNotEmpty() && canvas.flow.canvasSize.width > 0

    private fun shown(box: Bounds): Boolean {
        val seen = canvas.seen() ?: return false
        return box.x < seen.x + seen.width && box.x + box.width > seen.x &&
            box.y < seen.y + seen.height && box.y + box.height > seen.y
    }

    private fun across(box: Bounds): Boolean {
        val seen = canvas.seen() ?: return false
        return box.x >= seen.x - 1 && box.x + box.width <= seen.x + seen.width + 1
    }

    @Test fun keyboardAloneTraversesFiftyCardsAndDrivesTheCameraWithoutAPointer() = runBlocking(Dispatchers.Swing) {
        var selected by mutableStateOf<String?>(null)
        var level by mutableStateOf(C4Level.Code)
        var cleared = 0
        var outside = false
        val rig = MountRig(1200, 820) {
            Column {
                Box(Modifier.fillMaxWidth().height(800.dp)) {
                    CompositionLocalProvider(LocalGraphLevel provides GraphLevelStep(level) { level = it }) {
                        BlueprintGraph(layout, canvas, emptySet(), selected,
                            linkStyle = { LinkStyle(Color.Blue) },
                            frameLook = { BlueprintFrameLook(BlueprintBench.icon, "Chain") },
                            cardLook = { card -> look(card, selected) },
                            onCardClick = { selected = it },
                            onLinkClick = {},
                            onPaneClick = {
                                selected = null
                                cleared++
                            },
                            focusable = true)
                    }
                }
                Box(Modifier.size(20.dp).onFocusChanged { outside = it.isFocused }.focusable())
            }
        }
        suspend fun press(key: Key, shift: Boolean = false) {
            rig.key(key, shift)
            rig.frames(2)
            rig.until("The camera must land after $key") { landed() }
        }
        try {
            rig.until("The graph must mount and frame itself") { landed() }
            press(Key.Tab)
            assertNull(selected, "The first Tab only moves keyboard focus into the canvas")
            val order = GraphHops.of(cards, layout.links).order
            val visited = ArrayList<String>()
            repeat(cards.size) {
                press(Key.Tab)
                val id = assertNotNull(selected, "Tab ${visited.size + 1} must focus a card")
                visited += id
                assertTrue(shown(layout.cards.getValue(id)), "$id must be on screen after its hop")
            }
            assertEquals(order, visited, "Tab walks the topological order")
            assertEquals(cards.size, visited.toSet().size, "Every one of the fifty cards is reached once")
            press(Key.Tab)
            assertEquals(order.first(), selected, "The walk wraps")
            press(Key.Tab, shift = true)
            assertEquals(order.last(), selected, "Shift+Tab walks upstream")

            press(Key.Enter)
            val inspected = layout.cards.getValue(order.last())
            val seen = assertNotNull(canvas.seen())
            assertEquals(order.last(), selected, "Inspecting keeps the focus")
            val drift = seen.x + seen.width / 2 - (inspected.x + inspected.width / 2)
            assertTrue(abs(drift) < 1.0, "Enter centres the card: $drift")
            assertTrue(canvas.zoom >= .45, "Enter brings the card to a readable zoom: ${canvas.zoom}")

            press(Key.F)
            assertTrue(cards.all(::across), "F fits every card across the view")

            press(Key.Zero)
            assertTrue(abs(canvas.zoom - 1.0) < 1e-9, "0 resets the zoom: ${canvas.zoom}")
            assertTrue(shown(inspected), "Resetting keeps the focused card in view")

            press(Key.Escape)
            assertEquals(C4Level.Component, level)
            press(Key.Escape)
            press(Key.Escape)
            assertEquals(C4Level.System, level, "Esc rises one C4 level per press")
            assertEquals(0, cleared)
            press(Key.Escape)
            assertEquals(1, cleared, "At the top level Esc clears the focus instead")
            assertNull(selected)

            assertFalse(outside)
            press(Key.Tab)
            assertTrue(outside, "Esc then Tab leaves the canvas, so the keyboard is never trapped")
            assertNull(selected, "Leaving the canvas hops nowhere")
        } finally {
            rig.close()
        }
    }
}
