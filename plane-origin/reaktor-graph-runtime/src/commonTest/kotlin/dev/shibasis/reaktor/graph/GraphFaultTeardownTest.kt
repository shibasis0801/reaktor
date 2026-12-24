package dev.shibasis.reaktor.graph

import dev.shibasis.reaktor.core.memory.MemoryPressureBus
import dev.shibasis.reaktor.core.memory.MemoryPressureLevel
import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import dev.shibasis.reaktor.graph.capabilities.LifecycleCapabilityImpl
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.GraphChange
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.wire
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.consumes
import dev.shibasis.reaktor.portgraph.port.offered
import dev.shibasis.reaktor.portgraph.port.registerProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers

class GraphFaultTeardownTest {
    private fun application(): Graph {
        Reaktor.web()
        return Graph(dispatcher = Dispatchers.Unconfined, label = "fault-app")
    }

    private class FaultyProvider(
        graph: Graph,
        private val events: MutableList<String>,
    ) : BasicNode(graph, label = "provider") {
        val storage: ProviderPort<Storage> =
            registerProvider<Storage>("store", NamedStorage("store")).offered(Offer.Default)

        override fun close() {
            events += "provider-close"
            var superError: Throwable? = null
            try {
                super.close()
            } catch (t: Throwable) {
                superError = t
            }
            val ownError = IllegalStateException("provider-close-boom")
            if (superError != null) {
                superError.addSuppressed(ownError)
                throw superError
            }
            throw ownError
        }
    }

    private class FaultyConsumer(
        graph: Graph,
        private val events: MutableList<String>,
    ) : BasicNode(graph, label = "consumer") {
        val storage by consumes<Storage>()

        override fun onTransition(previous: Lifecycle, next: Lifecycle) {
            if (next == Lifecycle.Saving) {
                events += "consumer-saving"
                throw IllegalStateException("consumer-saving-boom")
            }
        }

        override fun close() {
            events += "consumer-close"
            var superError: Throwable? = null
            try {
                super.close()
            } catch (t: Throwable) {
                superError = t
            }
            val ownError = IllegalStateException("consumer-close-boom")
            if (superError != null) {
                superError.addSuppressed(ownError)
                throw superError
            }
            throw ownError
        }
    }

    @Test
    fun multiFaultCloseExecutesEveryFinalizerDetachesConsumersFirstAndAggregatesSuppressed() {
        val app = application()
        val bus = MemoryPressureBus()
        val events = mutableListOf<String>()

        app.onStructure { change ->
            if (change is GraphChange.Closed) {
                events += "listener-1-closed"
                throw IllegalStateException("listener-1-boom")
            }
        }
        app.onStructure { change ->
            if (change is GraphChange.Closed) {
                events += "listener-2-closed"
                app.onStructure { events += "stale-listener-fired" }
            }
        }
        app.onMemoryPressure(bus) { events += "graph-pressure:$it" }
        app.own(AutoCloseable { events += "graph-res-1" })
        app.own(
            AutoCloseable {
                events += "graph-res-2"
                throw IllegalStateException("graph-res-2-boom")
            },
        )

        val provider = app.Node { FaultyProvider(it, events) }
        provider.onMemoryPressure(bus) { events += "provider-pressure:$it" }
        provider.own(AutoCloseable { events += "provider-res-1" })
        provider.own(
            AutoCloseable {
                events += "provider-res-2"
                throw IllegalStateException("provider-res-2-boom")
            },
        )

        val consumer = app.Node { FaultyConsumer(it, events) }
        consumer.onMemoryPressure(bus) { events += "consumer-pressure:$it" }
        consumer.own(AutoCloseable { events += "consumer-res-1" })
        consumer.own(
            AutoCloseable {
                events += "consumer-res-2"
                throw IllegalStateException("consumer-res-2-boom")
            },
        )

        val child1 = app.Graph { Graph(it, label = "child-1") }
        child1.own(AutoCloseable { events += "child-1-res" })
        val child2 = app.Graph { Graph(it, label = "child-2") }
        child2.own(
            AutoCloseable {
                events += "child-2-res"
                throw IllegalStateException("child-2-boom")
            },
        )

        app.wire()
        assertEquals("store", consumer.storage().name)
        assertEquals(3, bus.listenerCount())

        val thrown = assertFailsWith<IllegalStateException> { app.close() }

        assertEquals(0, bus.listenerCount(), "Zero stale memory-pressure subscriptions may remain after close")
        assertTrue(app.nodes.isEmpty(), "All nodes must be detached even when earlier nodes throw")
        assertTrue(app.owned.isEmpty(), "All child graphs must be cleared on close")
        assertEquals(Lifecycle.Destroying, app.lifecycle.value)
        assertEquals(Lifecycle.Destroying, provider.lifecycle.value)
        assertEquals(Lifecycle.Destroying, consumer.lifecycle.value)

        val expectedOrder = listOf(
            "listener-1-closed",
            "listener-2-closed",
            "child-2-res",
            "child-1-res",
            "consumer-saving",
            "consumer-close",
            "consumer-res-2",
            "consumer-res-1",
            "provider-close",
            "provider-res-2",
            "provider-res-1",
            "graph-res-2",
            "graph-res-1",
        )
        assertEquals(expectedOrder, events)

        val allMessages = collectMessages(thrown)
        val expectedFaults = setOf(
            "listener-1-boom",
            "child-2-boom",
            "consumer-saving-boom",
            "consumer-res-2-boom",
            "consumer-close-boom",
            "provider-res-2-boom",
            "provider-close-boom",
            "graph-res-2-boom",
        )
        assertEquals(expectedFaults, allMessages)

        // Zero stale subscriptions: dispatching pressure or calling close again must be a clean no-op.
        events.clear()
        bus.dispatch(MemoryPressureLevel.Critical)
        app.close()
        assertEquals(emptyList(), events)

        // Late owned child graph on closed parent must be refused and closed immediately.
        var lateChildReleased = false
        val lateChild = app.Graph { parent ->
            Graph(parent, label = "late-child").also { g -> g.own(AutoCloseable { lateChildReleased = true }) }
        }
        assertTrue(lateChildReleased)
        assertFalse(lateChild in app.owned)
    }

    @Test
    fun lifecycleIllegalTransitionHistoryIsBounded() {
        val capability = LifecycleCapabilityImpl()
        repeat(100) {
            capability.transition(Lifecycle.Attaching)
        }
        assertEquals(LifecycleCapabilityImpl.MAX_ILLEGAL_TRANSITIONS, capability.illegalTransitions.size)
        capability.close()
        assertEquals(Lifecycle.Destroying, capability.lifecycle.value)
    }

    private fun collectMessages(root: Throwable): Set<String> {
        val out = LinkedHashSet<String>()
        val stack = ArrayDeque<Throwable>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            cur.message?.let { out.add(it) }
            for (sup in cur.suppressedExceptions) {
                stack.addLast(sup)
            }
        }
        return out
    }
}
