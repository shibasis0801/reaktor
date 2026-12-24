package dev.shibasis.reaktor.graph

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.GraphSlot
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.SlotContent
import dev.shibasis.reaktor.graph.core.tree
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GraphSlotTest {
    private class Built(
        val graphs: MutableMap<String, Graph> = linkedMapOf(),
        val closed: MutableList<String> = mutableListOf(),
    )

    private fun TestScope.slotFor(
        identity: MutableStateFlow<String?>,
        built: Built,
        failOn: String? = null,
    ): Pair<Graph, GraphSlot<String>> {
        Reaktor.web()
        val app = Graph(dispatcher = StandardTestDispatcher(testScheduler), label = "application")
        val slot = app.Node { parent ->
            GraphSlot(parent, identity) { key ->
                check(key != failOn) { "cannot build $key" }
                Graph(parent, label = key).also { graph ->
                    graph.own(AutoCloseable { built.closed += key })
                    built.graphs[key] = graph
                }
            }
        }
        slot.start()
        runCurrent()
        return app to slot
    }

    @Test
    fun theSlotFollowsItsIdentityAndRetiresEachPreviousGraph() = runTest {
        val identity = MutableStateFlow<String?>(null)
        val built = Built()
        val (app, slot) = slotFor(identity, built)
        assertIs<SlotContent.Empty>(slot.content.value)

        identity.value = "ada"
        runCurrent()
        val ada = assertIs<SlotContent.Held<String>>(slot.content.value)
        assertEquals("ada", ada.key)
        assertSame(built.graphs["ada"], slot.child)
        assertTrue(slot.child in app.tree(), "the held graph is part of the tree")
        assertEquals("ada", slot.identityOf(ada.graph))

        identity.value = "bob"
        runCurrent()
        assertEquals("bob", (slot.content.value as SlotContent.Held<String>).key)
        assertEquals(listOf("ada"), built.closed)
        assertNull(slot.identityOf(ada.graph))

        identity.value = null
        runCurrent()
        assertIs<SlotContent.Empty>(slot.content.value)
        assertEquals(listOf("ada", "bob"), built.closed)
        app.close()
    }

    @Test
    fun aFailedBuildRetiresThePreviousIdentityAndReportsTheFailure() = runTest {
        val identity = MutableStateFlow<String?>("ada")
        val built = Built()
        val (app, slot) = slotFor(identity, built, failOn = "mallory")

        identity.value = "mallory"
        runCurrent()
        val failed = assertIs<SlotContent.Failed<String>>(slot.content.value)
        assertEquals("mallory", failed.key)
        assertEquals(listOf("ada"), built.closed, "the previous identity's graph does not outlive the failure")
        assertNull(slot.child)

        identity.value = "bob"
        runCurrent()
        assertEquals("bob", (slot.content.value as SlotContent.Held<String>).key)
        app.close()
    }

    @Test
    fun closingTheSlotRetiresItsGraphAndStopsFollowing() = runTest {
        val identity = MutableStateFlow<String?>("ada")
        val built = Built()
        val (app, slot) = slotFor(identity, built)

        app.close()
        assertIs<SlotContent.Closed>(slot.content.value)
        assertEquals(listOf("ada"), built.closed)

        identity.value = "bob"
        runCurrent()
        assertEquals(setOf("ada"), built.graphs.keys, "a closed slot builds nothing more")
    }
}
