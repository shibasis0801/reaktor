package dev.shibasis.reaktor.portgraph

import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.portgraph.graph.teardownOrder
import dev.shibasis.reaktor.portgraph.node.PortNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PortGraphTeardownTest {
    @Test
    fun consumersGoDownBeforeTheProvidersTheyUseWhateverTheDeclarationOrder() {
        val closes = mutableListOf<String>()
        val graph = OfferGraph()
        val early = CodecSource(graph, "early-provider", closes)
        val firstUser = RecordingUser(graph, "first-user", closes)
        val secondUser = RecordingUser(graph, "second-user", closes)
        val late = CodecSource(graph, "late-provider", closes)
        listOf(early, firstUser, secondUser, late).forEach { assertTrue(graph.attach(it)) }
        connect(firstUser.codecs, early.port).getOrThrow()
        connect(secondUser.codecs, late.port).getOrThrow()

        assertEquals(listOf(secondUser, late, firstUser, early), teardownOrder(graph.nodes))

        graph.close()
        assertEquals(listOf("second-user", "late-provider", "first-user", "early-provider"), closes)
        assertTrue(graph.nodes.isEmpty())
    }

    @Test
    fun aCycleStillTearsDownEveryNodeOnce() {
        val graph = OfferGraph()
        val left = Relay(graph, "left")
        val right = Relay(graph, "right")
        val reader = RecordingUser(graph, "reader", mutableListOf())
        listOf(left, right, reader).forEach { graph.attach(it) }
        connect(left.codecs, right.port).getOrThrow()
        connect(right.codecs, left.port).getOrThrow()
        connect(reader.codecs, left.port).getOrThrow()

        val order = teardownOrder(graph.nodes)
        assertEquals(setOf(left, right, reader), order.toSet())
        assertEquals(3, order.size)
        assertTrue(order.indexOf(reader) < order.indexOf(left), "the reader still goes before what it reads")
    }

    @Test
    fun aClosedGraphRefusesEveryLaterNode() {
        val graph = OfferGraph()
        graph.attach(PortNode(graph, label = "before"))
        graph.close()

        assertTrue(graph.isClosing)
        assertFalse(graph.attach(PortNode(graph, label = "after")))
        assertTrue(graph.nodes.isEmpty())
        graph.close()
    }
}
