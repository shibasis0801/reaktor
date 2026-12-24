package dev.shibasis.reaktor.graph

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Route
import dev.shibasis.reaktor.graph.core.node.RouteBinding
import dev.shibasis.reaktor.graph.navigation.Payload
import dev.shibasis.reaktor.graph.ui.BottomNavigationContainer
import dev.shibasis.reaktor.graph.ui.ChildGraph
import kotlinx.coroutines.CoroutineName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class TabSelectionTest {
    private val icon = ImageVector.Builder("tab", 1.dp, 1.dp, 1f, 1f).build()

    @Test fun aTabTapActivatesItsGraphAndRecordsTheNavigation() {
        Reaktor.web()
        val root = Graph(label = "application")
        val chats = Graph(parentGraph = root, label = "chats")
        val you = Graph(parentGraph = root, label = "you")
        val tabs = BottomNavigationContainer(root, "/home", linkedMapOf(
            "chats" to ChildGraph(chats, "chats", "Chats", icon),
            "you" to ChildGraph(you, "you", "You", icon),
        ), "chats").also { root.attach(it) }
        root.addRoot(tabs.route, Payload())
        chats.addRoot(chats.Route("/chats") { RouteBinding(Payload()) }, Payload())
        you.addRoot(you.Route("/you") { RouteBinding(Payload()) }, Payload())
        root.captureNavigationContext = { CoroutineName("tab tap") }
        tabs.select("you")
        assertEquals("you", tabs.selected.value)
        assertSame(you, tabs.activeGraph)
        assertEquals(you.backStack.top.value?.id, you.navigationActivation.value?.entryId)
        assertEquals("tab tap", you.navigationActivation.value?.context?.get(CoroutineName)?.name)
        val activation = you.navigationActivation.value
        tabs.select("you")
        assertSame(activation, you.navigationActivation.value)
        root.close()
    }
}
