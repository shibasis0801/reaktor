package dev.shibasis.reaktor.blueprint.canvas

import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.editor.EditorCommands
import dev.shibasis.reaktor.blueprint.editor.viewerCommands
import dev.shibasis.reaktor.surface.Availability
import dev.shibasis.reaktor.surface.CommandId
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.KeyConvention
import dev.shibasis.reaktor.surface.KeyName
import dev.shibasis.reaktor.surface.KeyStroke
import dev.shibasis.reaktor.surface.find
import dev.shibasis.reaktor.surface.findings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphKeysTest {
    private val cards = listOf(
        Card("a", 0.0, 0.0, 200.0, 80.0, emptyList(), 0),
        Card("b", 300.0, 0.0, 200.0, 80.0, emptyList(), 0),
        Card("c", 600.0, 0.0, 200.0, 80.0, emptyList(), 0),
    )
    private val links = listOf(
        Link("a>b", "a", "b", null, null, LinkKind.Wire, listOf("a>b"), emptyList()),
        Link("b>c", "b", "c", null, null, LinkKind.Wire, listOf("b>c"), emptyList()),
    )

    @Test fun readModeKeysJoinTheViewerKeysWithoutAClashOnEitherConvention() {
        val read = CommandSet(viewerCommands(false).commands + GraphKeys.commands(3, true, true).commands)
        KeyConvention.entries.forEach { convention ->
            assertEquals(emptyList(), read.findings(convention), "$convention")
            assertEquals(GraphKeys.HopDown, read.find(KeyStroke(KeyName.Tab), convention)?.id)
            assertEquals(GraphKeys.HopUp, read.find(KeyStroke(KeyName.Tab, shift = true), convention)?.id)
            assertEquals(GraphKeys.Inspect, read.find(KeyStroke(KeyName.Enter), convention)?.id)
            assertEquals(GraphKeys.Rise, read.find(KeyStroke(KeyName.Escape), convention)?.id)
            assertEquals(GraphKeys.Fit, read.find(KeyStroke(KeyName.F), convention)?.id)
            assertEquals(GraphKeys.Reset, read.find(KeyStroke(KeyName.Digit0), convention)?.id)
            assertEquals("reset-zoom", read.find(KeyStroke(KeyName.Digit0, shift = true), convention)?.id?.value)
        }
    }

    @Test fun theViewerTableItselfStillNeverBindsEnterAndEditingKeepsItsOwnKeys() {
        assertNull(viewerCommands(false).find(KeyStroke(KeyName.Enter), KeyConvention.Mac))
        val editing = EditorCommands
        assertEquals("edit-add-node", editing.find(KeyStroke(KeyName.Tab), KeyConvention.Mac)?.id?.value)
        assertEquals("tool-frame", editing.find(KeyStroke(KeyName.F), KeyConvention.Pc)?.id?.value)
        assertEquals("tool-eraser-key", editing.find(KeyStroke(KeyName.Digit0), KeyConvention.Pc)?.id?.value)
        assertTrue(editing.commands.none { it.id.value.startsWith("graph-") }, "Graph keys never enter editing")
    }

    @Test fun keysThatHaveNothingToActOnAreUnavailableWithAReason() {
        fun availability(set: CommandSet, id: CommandId) = set.commands.single { it.id == id }.availability
        val empty = GraphKeys.commands(cards = 0, focused = false, rises = false)
        assertTrue(availability(empty, GraphKeys.HopDown) is Availability.Unavailable)
        assertTrue(availability(empty, GraphKeys.Inspect) is Availability.Unavailable)
        assertTrue(availability(empty, GraphKeys.Rise) is Availability.Unavailable)
        assertEquals(Availability.Available, availability(empty, GraphKeys.Fit))
        assertEquals(Availability.Available, availability(empty, GraphKeys.Reset))
        val focused = GraphKeys.commands(cards = 3, focused = true, rises = false)
        assertEquals(Availability.Available, availability(focused, GraphKeys.Inspect))
        assertEquals(Availability.Available, availability(focused, GraphKeys.HopUp))
    }

    @Test fun theCursorFollowsAHostSelectionAndOutlivesAHostThatKeepsNone() {
        val hops = lazy { GraphHops.of(cards, links) }
        val following = HopCursor()
        following.moved("b", selected = null)
        assertEquals("b", following.current("b", hops), "A host that selects the hop is followed")
        assertEquals("c", following.current("c", hops), "A later host selection wins")
        val silent = HopCursor()
        silent.moved("b", selected = "a")
        assertEquals("b", silent.current("a", hops), "A host that ignores the hop still lets the hop stand")
        silent.clear(selected = "a")
        assertEquals("a", silent.current("a", hops))
        assertEquals(3, hops.value.size)
        assertNull(HopCursor().current("ghost", hops), "Focus outside the graph is no focus")
    }

    @Test fun navigationRunsEachKeyAgainstTheNewestFocus() {
        val state = GraphCanvasState()
        var focus: String? = null
        val log = ArrayList<String>()
        val navigation = GraphNavigation(
            hops = lazy { GraphHops.of(cards, links) },
            cards = cards.size,
            focus = { focus },
            rises = false,
            bounds = { id -> cards.firstOrNull { it.id == id } },
            hop = { id ->
                log += "hop:$id"
                focus = id
            },
            inspect = { log += "inspect:$it" },
            rise = { log += "rise" },
        )
        repeat(3) { assertTrue(navigation.navigate(GraphKeys.HopDown, state)) }
        assertTrue(navigation.navigate(GraphKeys.HopUp, state))
        assertTrue(navigation.navigate(GraphKeys.Inspect, state))
        assertTrue(navigation.navigate(GraphKeys.Rise, state))
        assertEquals(listOf("hop:a", "hop:b", "hop:c", "hop:b", "inspect:b", "rise"), log)
        state.zoomTo(2.0)
        assertTrue(navigation.navigate(GraphKeys.Reset, state))
        assertEquals(1.0, state.zoom)
        assertFalse(navigation.navigate(CommandId("fit"), state), "Viewer commands stay with the viewer")
    }
}
