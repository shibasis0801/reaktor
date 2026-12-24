package dev.shibasis.reaktor.portgraph.graph

import dev.shibasis.reaktor.portgraph.port.PortCapability

/**
 * The order to take [members] down in: reverse topological, so every node goes before the
 * providers it consumes from and can still reach them while it shuts down.
 *
 * Only edges between [members] count. A cycle is cut where the walk first comes back into it, and
 * nodes with no dependency between them keep their declaration order reversed — the newest first,
 * as a stack unwinds. [order] answers it for the members' [Topology]; a graph passes its kernel's.
 */
fun <N : PortCapability> teardownOrder(
    members: Collection<N>,
    order: (Topology) -> IntArray = Topology::teardown,
): List<N> {
    val nodes = members.toList()
    return order(Topology.of(nodes)).map { nodes[it] }
}
