package dev.shibasis.reaktor.graph.core

import dev.shibasis.reaktor.graph.core.node.ContainerNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.portgraph.graph.disconnect
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.flattenedValues
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.update

/**
 * Re-evaluates wiring across the graph tree: prunes edges whose provider closed or detached,
 * attaches newly visible providers (including higher-priority overrides and standby fallbacks),
 * and wires any newly attached consumer ports.
 */
fun Graph.rewire(allowIncomplete: Boolean = false): WiringReport =
    rewireTree(allowIncomplete = allowIncomplete, retiring = emptySet())

internal fun Graph.rewireTree(
    allowIncomplete: Boolean = false,
    retiring: Set<Graph> = emptySet(),
): WiringReport {
    val graphs = tree().filterNot { it in retiring }
    graphs.forEach { graph -> graph.wirings.update { it + 1 } }
    try {
        graphs.forEach(::pruneStaleEdges)
        if (retiring.isEmpty()) graphs.forEach { it.autoWire() }
        val resolver = OfferResolver(kernel, includeConnected = true, retiring = retiring)
        graphs.forEach { resolver.connectKeyed(it) }
        graphs.forEach { resolver.connectAny(it) }
        if (!allowIncomplete) graphs.forEach { it.requireFullyWired() }
        return wiringReport()
    } finally {
        graphs.forEach { graph -> graph.wirings.update { it - 1 } }
    }
}

/**
 * Installs automatic dynamic rewiring on this graph and every owned child graph in its subtree.
 * Any attach, detach, or owned-graph swap triggers a re-entrant-safe [rewire].
 */
fun Graph.liveRewire(allowIncomplete: Boolean = true): AutoCloseable =
    LiveRewireWatcher(this, allowIncomplete).apply { attachTree(this@liveRewire) }

/**
 * Replaces an owned [previous] subgraph with [buildNext] atomically: builds and wires the
 * replacement into the parent tree before closing [previous], leaving zero unconnected gap for
 * consumers during pack replacement.
 */
fun <G : Graph> Graph.replaceSubgraph(previous: G, buildNext: (Graph) -> G): G {
    val replacement = Graph(buildNext)
    try {
        val root = generateSequence(this) { it.parentGraph }.last()
        root.rewireTree(allowIncomplete = true, retiring = setOf(previous))
    } catch (failure: Throwable) {
        replacement.close()
        throw failure
    }
    previous.close()
    return replacement
}

private class LiveRewireWatcher(
    private val root: Graph,
    private val allowIncomplete: Boolean,
) : AutoCloseable {
    private val active = atomic(true)
    private val running = atomic(false)
    private val subscriptions = atomic<Map<Graph, () -> Unit>>(emptyMap())

    fun attachTree(subtree: Graph) {
        subtree.tree().forEach(::subscribe)
    }

    private fun subscribe(member: Graph) {
        if (member.isClosing || member in subscriptions.value) return
        val detach = member.onStructure { change -> onGraphChange(change) }
        registerSubscription(member, detach)
    }

    private fun registerSubscription(member: Graph, detach: () -> Unit) {
        while (true) {
            val current = subscriptions.value
            if (member in current || !active.value) {
                detach()
                return
            }
            if (subscriptions.compareAndSet(current, current + (member to detach))) return
        }
    }

    private fun onGraphChange(change: GraphChange) {
        if (change is GraphChange.Owned) attachTree(change.graph)
        if (change is GraphChange.Closed) return
        if (!active.value || !running.compareAndSet(false, true)) return
        try {
            if (!root.isClosing) {
                attachTree(root)
                root.rewireTree(allowIncomplete = allowIncomplete)
            }
        } finally {
            running.value = false
        }
    }

    override fun close() {
        if (!active.compareAndSet(true, false)) return
        subscriptions.getAndSet(emptyMap()).values.forEach { it() }
    }
}

private fun pruneStaleEdges(graph: Graph) {
    graph.nodes.forEach { node ->
        node.consumerPorts.flattenedValues().forEach(::pruneConsumer)
    }
}

private fun pruneConsumer(consumer: ConsumerPort<Any>) {
    consumer.edges.forEach { edge ->
        val provider = edge.provider
        val ownedRoute = (consumer.owner as? ContainerNode)?.route === provider.owner
        val detached = !ownedRoute && (provider.owner as? Node)?.let { owner -> owner !in owner.graph.nodes } == true
        if (provider.isClosed || detached) disconnect(consumer, provider, Any::class)
    }
}
