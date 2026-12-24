package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.graph.NamedStorage
import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.Storage
import dev.shibasis.reaktor.graph.StorageNode
import dev.shibasis.reaktor.graph.StorageUser
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.cyclicNodes
import dev.shibasis.reaktor.graph.core.isRelied
import dev.shibasis.reaktor.graph.core.kernel
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.wire
import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.consumesAll
import dev.shibasis.reaktor.portgraph.port.registerProvider
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Echo(graph: Graph, name: String) : BasicNode(graph, label = name) {
    val storage: ProviderPort<Storage> = registerProvider<Storage>(name, NamedStorage(name))
    val peers by consumesAll<Storage>()
}

class GraphDependenciesTest {
    private fun application(backend: KernelBackend = KernelBackend.Auto): Graph {
        Reaktor.web()
        return Graph(dispatcher = Dispatchers.Unconfined, label = "application", kernelBackend = backend)
    }

    @Test
    fun aProviderIsReliedOnUntilItsLastConsumerLeaves() {
        val app = application()
        val store = app.Node { StorageNode(it, "store") }
        val user = app.Node { StorageUser(it) }
        app.wire()

        assertTrue(app.isRelied(store))
        assertFalse(app.isRelied(user))
        app.detach(user)
        assertFalse(app.isRelied(store))
        val other = application()
        assertFalse(other.isRelied(store), "a node outside the graph is relied on by none of its nodes")
        other.close()
        app.close()
    }

    @Test
    fun nodesConsumingFromEachOtherSitOnACycle() {
        val app = application()
        val (left, right, alone) = listOf("left", "right", "alone").map { name -> app.Node { Echo(it, name) } }
        connect(left.peers, right.storage).getOrThrow()
        connect(right.peers, left.storage).getOrThrow()
        connect(alone.peers, left.storage).getOrThrow()

        assertEquals(listOf<Node>(left, right), app.cyclicNodes())
        assertTrue(app.isRelied(left))
        assertFalse(app.isRelied(alone))
        app.close()
    }

    @Test
    fun childGraphsInheritTheBackendTheirParentAsksFor() {
        val app = application(KernelBackend.PureKotlin)
        val session = app.Graph { Graph(it, label = "session") }
        assertEquals(KernelBackend.PureKotlin, session.kernelBackend)
        assertEquals(KernelBackend.PureKotlin, session.kernel.backend)
        app.close()
    }
}
