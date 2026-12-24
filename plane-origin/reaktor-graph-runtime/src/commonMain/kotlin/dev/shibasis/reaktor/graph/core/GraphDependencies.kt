package dev.shibasis.reaktor.graph.core

import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.kernel.GraphKernel
import dev.shibasis.reaktor.portgraph.graph.Topology

/** The graph kernel this graph's [Graph.kernelBackend] selects. */
val Graph.kernel: GraphKernel get() = GraphKernel.select(kernelBackend)

/** The nodes of this graph that lie on a dependency cycle among its nodes, in declaration order. */
fun Graph.cyclicNodes(): List<Node> {
    val members = nodes.toList()
    val cyclic = kernel.cycles(Topology.of(members))
    return members.filterIndexed { at, _ -> cyclic[at] }
}

/**
 * True while another node of this graph consumes from [node], so draining [node] now would take a
 * provider out from under a live consumer. Every attached node counts as active; a node outside this
 * graph is relied on by none of its nodes.
 */
fun Graph.isRelied(node: Node): Boolean {
    val members = nodes.toList()
    val at = members.indexOf(node)
    if (at < 0) return false
    return kernel.relied(Topology.of(members), BooleanArray(members.size) { true })[at]
}
