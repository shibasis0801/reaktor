package dev.shibasis.reaktor.graph

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.consumes
import dev.shibasis.reaktor.portgraph.port.consumesAll
import dev.shibasis.reaktor.portgraph.port.consumesOptional
import dev.shibasis.reaktor.portgraph.port.offered
import dev.shibasis.reaktor.portgraph.port.registerProvider

interface Storage {
    val name: String
}

class NamedStorage(override val name: String) : Storage

class StorageNode(
    graph: Graph,
    name: String,
    offer: Offer = Offer.Default,
    private val closes: MutableList<String> = mutableListOf(),
) : BasicNode(graph, label = name) {
    val storage: ProviderPort<Storage> = registerProvider<Storage>(name, NamedStorage(name)).offered(offer)

    override fun close() {
        closes += label
        super.close()
    }
}

class StorageUser(graph: Graph, region: String = "", private val closes: MutableList<String> = mutableListOf()) :
    BasicNode(graph, label = "user") {
    val storage by consumes<Storage>(partition = region)

    override fun close() {
        closes += label
        super.close()
    }
}

class OptionalStorageUser(graph: Graph) : BasicNode(graph, label = "optional-user") {
    val storage by consumesOptional<Storage>()
}

class StorageAudit(graph: Graph, region: String = "") : BasicNode(graph, label = "audit") {
    val stores by consumesAll<Storage>(partition = region)
}
