package dev.shibasis.reaktor.graph.contracts

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.Subgraph
import dev.shibasis.reaktor.graph.core.export
import dev.shibasis.reaktor.graph.core.liveRewire
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.GraphSlot
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.SlotContent
import dev.shibasis.reaktor.graph.core.replaceSubgraph
import dev.shibasis.reaktor.graph.core.rewire
import dev.shibasis.reaktor.graph.core.wire
import dev.shibasis.reaktor.graph.di.Dependency
import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.portgraph.graph.rebind
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.consumes
import dev.shibasis.reaktor.portgraph.port.consumesAll
import dev.shibasis.reaktor.portgraph.port.offered
import dev.shibasis.reaktor.portgraph.port.provides
import dev.shibasis.reaktor.portgraph.port.registerProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GraphContractRebindingTest {
    private interface ServicePack {
        val version: String
    }

    private class PackImpl(override val version: String) : ServicePack

    private interface Channel<T> {
        fun sample(): T
    }

    private class StringChannel(private val text: String) : Channel<String> {
        override fun sample(): String = text
    }

    private class IntChannel(private val number: Int) : Channel<Int> {
        override fun sample(): Int = number
    }

    private class PackProviderNode(
        graph: Graph,
        version: String,
        offer: Offer = Offer.Default,
        key: String = "pack",
    ) : BasicNode(graph) {
        val pack = registerProvider<ServicePack>(key, PackImpl(version)).offered(offer)
    }

    private class PackConsumerNode(
        graph: Graph,
        key: String = "pack",
        strictKey: Boolean = false,
    ) : BasicNode(graph) {
        val pack by consumes<ServicePack>(name = key, strictKey = strictKey)
    }

    private class PackFanInNode(graph: Graph) : BasicNode(graph) {
        val packs by consumesAll<ServicePack>()
    }

    private class PackSubgraph(
        parent: Graph,
        val version: String,
        offer: Offer = Offer.Default,
    ) : Subgraph(parent, label = "pack-$version") {
        val provider = export(Node { PackProviderNode(it, version, offer) })
    }

    private class GenericHostNode(graph: Graph) : BasicNode(graph) {
        val strings by provides<Channel<String>>(StringChannel("ok"), name = "ch")
        val ints by provides<Channel<Int>>(IntChannel(99), name = "ch")
    }

    private class GenericReaderNode(graph: Graph) : BasicNode(graph) {
        val strings by consumes<Channel<String>>(name = "ch")
        val ints by consumes<Channel<Int>>(name = "ch")
    }

    @Test
    fun headlessGraphRunsWithoutGlobalDependencyBootstrap() {
        val previous = Feature.Dependency
        Feature.Dependency = null
        try {
            Graph(label = "headless").use { graph ->
                graph.Node(::GenericHostNode)
                val reader = graph.Node(::GenericReaderNode)
                graph.wire()
                assertEquals("ok", reader.strings().sample())
                assertEquals(99, reader.ints().sample())
            }
        } finally {
            Feature.Dependency = previous
        }
    }

    @Test
    fun strictKeysPreventCrossKeyFallbackDuringAutoWireAndOfferResolution() {
        Graph(label = "strict-keys").use { graph ->
            graph.Node { PackProviderNode(it, "secondary", key = "secondary") }
            graph.Node { PackConsumerNode(it, key = "primary", strictKey = true) }
            assertFailsWith<IllegalArgumentException> { graph.wire() }
        }

        Graph(label = "strict-blank-refusal").use { graph ->
            graph.Node { PackProviderNode(it, "unnamed", key = "") }
            graph.Node { PackConsumerNode(it, key = "primary", strictKey = true) }
            assertFailsWith<IllegalArgumentException> { graph.wire() }
        }
    }

    @Test
    fun liveRewireBindsDynamicPackOverridesAndFallsBackDeterministically() {
        Graph(label = "live-rewire").use { graph ->
            graph.Node { PackProviderNode(it, "base", Offer(priority = 0)) }
            val consumer = graph.Node { PackConsumerNode(it) }
            val fanIn = graph.Node(::PackFanInNode)
            graph.wire()
            assertEquals("base", consumer.pack().version)

            graph.liveRewire().use {
                val beta = graph.Node { PackProviderNode(it, "beta", Offer(priority = 50), key = "pack") }
                assertEquals("beta", consumer.pack().version)
                assertEquals(listOf("beta", "base"), fanIn.packs.all().map { it.version })

                val alpha = graph.Node { PackProviderNode(it, "alpha", Offer(priority = 100), key = "pack") }
                assertEquals("alpha", consumer.pack().version)
                assertEquals(listOf("alpha", "beta", "base"), fanIn.packs.all().map { it.version })

                graph.detach(alpha)
                assertEquals("beta", consumer.pack().version)
                graph.detach(beta)
                assertEquals("base", consumer.pack().version)
            }
        }
    }

    @Test
    fun packReplacementViaGraphSlotAndReplaceSubgraphHasZeroUnconnectedGap() = runTest {
        val identity = MutableStateFlow<String?>("v1")
        val observed = mutableListOf<String?>()
        Graph(dispatcher = StandardTestDispatcher(testScheduler), label = "pack-host").use { graph ->
            val consumer = graph.Node { PackConsumerNode(it) }
            val slot = graph.Node { parent ->
                GraphSlot(parent, identity) { version -> PackSubgraph(parent, version) }
            }
            slot.start()
            runCurrent()
            assertEquals("v1", consumer.pack().version)

            for (version in listOf("v2", "v3", "v4", "v5")) {
                identity.value = version
                runCurrent()
                observed += consumer.pack.impl?.version
                assertIs<SlotContent.Held<String>>(slot.content.value)
                assertEquals(version, consumer.pack().version)
            }
            assertTrue(observed.all { it != null })

            val sub1 = graph.Graph { PackSubgraph(it, "sub1", Offer(priority = 10)) }
            graph.rewire()
            assertEquals("sub1", consumer.pack().version)
            val sub2 = graph.replaceSubgraph(sub1) { PackSubgraph(it, "sub2", Offer(priority = 10)) }
            assertEquals("sub2", consumer.pack().version)
            assertNotNull(consumer.pack.impl)
            sub2.close()
        }
    }

    @Test
    fun oneMillionBindingTransitionsStayConsistentWithoutLeaks() {
        Graph(label = "million-transitions").use { graph ->
            val providerA = graph.Node { PackProviderNode(it, "a-0") }.pack
            val providerB = graph.Node { PackProviderNode(it, "b-0") }.pack
            val consumer = graph.Node { PackConsumerNode(it) }.pack
            connect(consumer, providerA).getOrThrow()

            val totalTransitions = 1_000_000
            val swapInterval = 10_000
            val implA = PackImpl("a")
            val implB = PackImpl("b")
            var activeProvider = providerA

            for (step in 1..totalTransitions) {
                if (step % swapInterval == 0) {
                    activeProvider = if (activeProvider === providerA) providerB else providerA
                    rebind(consumer, activeProvider).getOrThrow()
                } else {
                    val nextImpl = if ((step and 1) == 0) implA else implB
                    activeProvider.update(nextImpl)
                }
                val seen = consumer.impl
                assertNotNull(seen, "Consumer went unconnected at step $step")
            }

            assertEquals(1, consumer.edges.size)
            assertEquals(1, providerA.edges.size + providerB.edges.size)
        }
    }
}
