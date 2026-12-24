@file:Suppress("UNCHECKED_CAST")

package dev.shibasis.reaktor.graph.core.node

import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapability
import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapabilityImpl
import dev.shibasis.reaktor.core.memory.MemoryPressure
import dev.shibasis.reaktor.core.memory.MemoryPressureBus
import dev.shibasis.reaktor.core.memory.MemoryPressureLevel
import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import dev.shibasis.reaktor.graph.capabilities.LifecycleCapability
import dev.shibasis.reaktor.graph.capabilities.LifecycleCapabilityImpl
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.TeardownFaults
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.PortCapability
import dev.shibasis.reaktor.portgraph.port.PortCapabilityImpl
import dev.shibasis.reaktor.portgraph.port.flattenedValues
import dev.shibasis.reaktor.graph.navigation.Payload
import dev.shibasis.reaktor.portgraph.node.PortNode
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.js.JsExport
import kotlin.uuid.Uuid

@JsExport
sealed class Node(
    override val graph: Graph,
    dispatcher: CoroutineDispatcher = graph.coroutineDispatcher,
    override val id: Uuid = Uuid.random(),
    override val label: String = "",
    portCapability: PortCapability = PortCapabilityImpl()
): PortNode<Graph>(graph, id, label, portCapability),
    LifecycleCapability,
    ConcurrencyCapability
{
    private val lifecycleCapability = LifecycleCapabilityImpl()
    private val concurrencyCapability = ConcurrencyCapabilityImpl(
        graph.coroutineScope.coroutineContext,
        dispatcher
    )
    private val closed = atomic(false)
    private val ownedResources = atomic<List<AutoCloseable>>(emptyList())

    open val kind: NodeKind get() = NodeKind.Node

    override val lifecycle get() = lifecycleCapability.lifecycle
    override val illegalTransitions get() = lifecycleCapability.illegalTransitions
    override fun recordIllegalTransition(current: Lifecycle, attempted: Lifecycle) =
        lifecycleCapability.recordIllegalTransition(current, attempted)
    override val coroutineScope get() = concurrencyCapability.coroutineScope
    override val coroutineDispatcher get() = concurrencyCapability.coroutineDispatcher

    /**
     * Binds an [AutoCloseable] resource (Arena, native borrow, subscription) to this node's
     * deterministic lifetime. Resources close in LIFO order after node coroutines cancel.
     */
    @JsExport.Ignore
    fun <T : AutoCloseable> own(resource: T): T {
        while (true) {
            if (closed.value) {
                resource.close()
                throw IllegalStateException("Node '$label' is already closed")
            }
            val current = ownedResources.value
            if (ownedResources.compareAndSet(current, current + resource)) {
                if (closed.value) {
                    var removed = false
                    while (true) {
                        val snapshot = ownedResources.value
                        val index = snapshot.indexOfLast { it === resource }
                        if (index < 0) break
                        val next = snapshot.toMutableList().apply { removeAt(index) }
                        if (ownedResources.compareAndSet(snapshot, next)) {
                            removed = true
                            break
                        }
                    }
                    if (removed) resource.close()
                    throw IllegalStateException("Node '$label' is already closed")
                }
                return resource
            }
        }
    }

    @JsExport.Ignore
    fun onMemoryPressure(
        bus: MemoryPressureBus = MemoryPressure.bus,
        handler: (MemoryPressureLevel) -> Unit,
    ): AutoCloseable = own(bus.subscribe(handler))

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val faults = TeardownFaults()
        faults.run { concurrencyCapability.close() }
        ownedResources.getAndSet(emptyList()).asReversed().forEach { resource ->
            faults.run { resource.close() }
        }
        consumerPorts.flattenedValues().forEach { port -> faults.run { port.close() } }
        providerPorts.flattenedValues().forEach { port -> faults.run { port.close() } }
        faults.run { lifecycleCapability.close() }
        faults.throwIfAny()
    }

    interface Stateful<State> {
        val state: MutableStateFlow<State>
    }

    interface Routable {
        val routeBinding: ConsumerPort<out RouteBinding<out Payload>>
    }

    override fun toString(): String {
        return "[${this::class.simpleName}] label='$label' id='$id' inputs=${consumerPorts.flattenedValues().size} outputs=${providerPorts.flattenedValues().size}"
    }
}

fun<N: Node> Graph.Node(builder: (Graph) -> N): N {
    val node = builder(this)
    attach(node)
    return node
}
