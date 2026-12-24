package dev.shibasis.reaktor.portgraph

import dev.shibasis.reaktor.portgraph.graph.PortGraph
import dev.shibasis.reaktor.portgraph.node.PortNode
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.consumes
import dev.shibasis.reaktor.portgraph.port.consumesAll
import dev.shibasis.reaktor.portgraph.port.consumesOptional
import dev.shibasis.reaktor.portgraph.port.registerProvider

interface Codec {
    val label: String
}

class NamedCodec(override val label: String) : Codec

class OfferGraph : PortGraph<OfferGraph, PortNode<OfferGraph>>()

class CodecUser(graph: OfferGraph, region: String = "") : PortNode<OfferGraph>(graph, label = "user") {
    val codec by consumes<Codec>(partition = region)
    val fallback by consumesOptional<Codec>(partition = region)
    val codecs by consumesAll<Codec>(partition = region)
}

class CodecSource(graph: OfferGraph, label: String, private val closes: MutableList<String>) :
    PortNode<OfferGraph>(graph, label = label) {
    val port: ProviderPort<Codec> = registerProvider<Codec>(label, NamedCodec(label))

    override fun close() {
        closes += label
        super.close()
    }
}

class RecordingUser(graph: OfferGraph, label: String, private val closes: MutableList<String>) :
    PortNode<OfferGraph>(graph, label = label) {
    val codecs by consumesAll<Codec>()

    override fun close() {
        closes += label
        super.close()
    }
}

class Relay(graph: OfferGraph, label: String) : PortNode<OfferGraph>(graph, label = label) {
    val port: ProviderPort<Codec> = registerProvider<Codec>(label, NamedCodec(label))
    val codecs by consumesAll<Codec>()
}
