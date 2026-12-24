package dev.shibasis.reaktor.graph

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.wire
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphTeardownTest {
    private fun application(): Graph {
        Reaktor.web()
        return Graph(dispatcher = Dispatchers.Unconfined, label = "application")
    }

    @Test
    fun closingDetachesConsumersBeforeTheProvidersTheyUse() {
        val closes = mutableListOf<String>()
        val app = application()
        app.Node { StorageNode(it, "store", closes = closes) }
        val user = app.Node { StorageUser(it, closes = closes) }
        app.wire()
        assertEquals("store", user.storage().name)

        app.close()
        assertEquals(listOf("user", "store"), closes)
    }

    @Test
    fun ownedChildGraphsCloseBeforeTheNodesTheyConsume() {
        val closes = mutableListOf<String>()
        val app = application()
        app.Node { StorageNode(it, "app-store", closes = closes) }
        val session = app.Graph { Graph(it, label = "session") }
        session.Node { StorageUser(it, closes = closes) }
        app.wire()

        app.close()
        assertEquals(listOf("user", "app-store"), closes)
    }

    @Test
    fun aClosedGraphRefusesANewNodeAndClosesIt() {
        val app = application()
        app.close()
        var released = false
        val late = app.Node { graph ->
            BasicNode(graph).also { node -> runCatching { node.own(AutoCloseable { released = true }) } }
        }
        assertFalse(app.attach(late))
        assertTrue(app.nodes.isEmpty())
        assertTrue(released, "the refused node was closed, so what it owned was released")
    }
}
