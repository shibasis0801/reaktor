package dev.shibasis.reaktor.portgraph.graph

import dev.shibasis.reaktor.portgraph.Unique
import dev.shibasis.reaktor.portgraph.attach.Attachable
import dev.shibasis.reaktor.portgraph.attach.Attachments
import dev.shibasis.reaktor.portgraph.node.PortNode
import dev.shibasis.reaktor.portgraph.traversal.Visitable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlin.js.JsExport
import kotlin.uuid.Uuid

/** Lifecycle callback fired whenever a node is dynamically attached to or detached from a [PortGraph]. */
interface PortGraphNodeListener<N> {
    fun onAttached(node: N) {}
    fun onDetached(node: N) {}
}

@JsExport
open class PortGraph<Self: PortGraph<Self, N>, N: PortNode<Self>>(
    override val id: Uuid = Uuid.random(),
    override val label: String = ""
): Unique, Visitable, Attachable by Attachments() {
    private val nodesById = atomic<Map<Uuid, N>>(emptyMap())
    private val nodeListeners = atomic<List<PortGraphNodeListener<N>>>(emptyList())
    private val closedFlag = atomic(false)

    /** True once [close] has begun. A closed graph refuses every [attach]. */
    val isClosing: Boolean
        get() = closedFlag.value

    /** Claims the close: true for exactly one caller, which then owns the teardown. */
    protected fun markClosing(): Boolean = closedFlag.compareAndSet(false, true)

    val nodes: Collection<N>
        get() = nodesById.value.values

    @JsExport.Ignore
    fun addNodeListener(listener: PortGraphNodeListener<N>) {
        nodeListeners.update { it + listener }
    }

    @JsExport.Ignore
    fun removeNodeListener(listener: PortGraphNodeListener<N>) {
        nodeListeners.update { current -> current.filterNot { it === listener } }
    }

    /**
     * Adds [node], or refuses with `false` when it is already present or the graph is closed. A
     * node that lands while a close is under way is taken straight back out, so no node can end up
     * attached to a graph that has finished tearing down.
     */
    open fun attach(node: N): Boolean {
        while (true) {
            if (isClosing) return false
            val current = nodesById.value
            if (node.id in current) return false
            if (nodesById.compareAndSet(current, current + (node.id to node))) {
                if (isClosing) {
                    withdraw(node)
                    return false
                }
                nodeListeners.value.forEach { it.onAttached(node) }
                return true
            }
        }
    }

    private fun withdraw(node: N) {
        while (true) {
            val current = nodesById.value
            if (current[node.id] !== node) return
            if (nodesById.compareAndSet(current, current - node.id)) return
        }
    }

    open fun detach(node: N): Boolean {
        while (true) {
            val current = nodesById.value
            if (current[node.id] !== node) return false
            if (nodesById.compareAndSet(current, current - node.id)) {
                nodeListeners.value.forEach { it.onDetached(node) }
                return true
            }
        }
    }

    @JsExport.Ignore
    open fun members(): List<Visitable> = nodes.toList()

    /**
     * Closes every node in reverse topological order, consumers before the providers they use.
     * From the moment it starts, the graph refuses every attach.
     */
    open fun close() {
        if (!markClosing()) return
        teardownOrder(nodes).forEach { node ->
            node.close()
            detach(node)
        }
    }

    fun node(id: Uuid): N? = nodesById.value[id]

    @JsExport.Ignore
    inline fun<reified T : N> nodesByType(): List<T> =
        nodes.filterIsInstance<T>()

    override fun toString(): String {
        return "[PortGraph] label='$label' id='$id' nodes=${nodes.size}"
    }
}

fun<G: PortGraph<G, N>, N: PortNode<G>> G.Graph(builder: (G) -> G): G = builder(this)
