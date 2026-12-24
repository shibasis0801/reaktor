package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.graph.OptionalStorageUser
import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.Storage
import dev.shibasis.reaktor.graph.StorageAudit
import dev.shibasis.reaktor.graph.StorageNode
import dev.shibasis.reaktor.graph.StorageUser
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.cyclicNodes
import dev.shibasis.reaktor.graph.core.isRelied
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.wire
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.Offer
import kotlinx.coroutines.Dispatchers
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real graphs wired and torn down on each core: every binding, drain answer and close must match. */
class GraphWiringParityTest {
    private val regions = listOf("", "eu", "us")

    @Test
    fun bothCoresWireAndTearDownRandomGraphsAlike() {
        val seeds = Random(seed = 0x91AF)
        val outcomes = List(size = 150) { seeds.nextLong() }.map { seed ->
            val (pure, native) = listOf(KernelBackend.PureKotlin, KernelBackend.NativeCpp).map { outcome(it, seed) }
            assertEquals(pure, native, "graph from seed $seed")
            pure
        }
        assertTrue(outcomes.any { it.first() == "wired" } && outcomes.any { it.first() != "wired" })
    }

    private fun outcome(backend: KernelBackend, seed: Long): List<String> {
        Reaktor.web()
        val random = Random(seed)
        val closes = mutableListOf<String>()
        val app = Graph(dispatcher = Dispatchers.Unconfined, label = "application", kernelBackend = backend)
        val session = app.Graph { Graph(it, label = "session") }
        val scopes = listOf(app, session)
        repeat(random.nextInt(from = 1, until = 7)) { index ->
            val offer = Offer(regions.random(random), random.nextInt(from = -1, until = 3), random.nextInt(until = 3))
            scopes.random(random).Node { StorageNode(it, "p$index", offer, closes) }
        }
        val ports = List(random.nextInt(from = 1, until = 6)) { consumer(scopes.random(random), random, closes) }
        val wiring = runCatching { app.wire() }.exceptionOrNull()?.let { it::class.simpleName } ?: "wired"
        val bindings = ports.map { port -> port.edges.joinToString { it.provider.impl.name } }
        val drains = scopes.flatMap { scope ->
            scope.nodes.map { "${it.label} ${scope.isRelied(it)}" } + scope.cyclicNodes().map { it.label }
        }
        app.close()
        return listOf(wiring) + bindings + drains + closes
    }

    private fun consumer(scope: Graph, random: Random, closes: MutableList<String>): ConsumerPort<Storage> {
        val region = regions.random(random)
        return when (random.nextInt(until = 3)) {
            0 -> scope.Node { StorageUser(it, region, closes) }.storage
            1 -> scope.Node { OptionalStorageUser(it) }.storage
            else -> scope.Node { StorageAudit(it, region) }.stores
        }
    }
}
