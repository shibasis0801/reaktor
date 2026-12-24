package dev.shibasis.reaktor.portgraph.port

import dev.shibasis.reaktor.portgraph.edge.Edge
import dev.shibasis.reaktor.portgraph.graph.disconnectInternal
import dev.shibasis.reaktor.portgraph.port.Type.Companion.Type
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.properties.PropertyDelegateProvider

/**
 * A consumer's connections as one immutable snapshot: its edges in rank order and the
 * implementation calls go to. Publishing both through a single reference is what keeps a reader
 * from pairing one provider's edge with another provider's implementation mid-rewire.
 */
internal class Linked<Functionality : Any>(
    val edges: List<Edge<Functionality>>,
    val active: Functionality? = edges.firstOrNull()?.provider?.impl,
)

private val EdgeRanking: Comparator<Edge<*>> = Comparator { first, second ->
    OfferRanking.compare(first.provider, second.provider)
}

@JsExport
open class ConsumerPort<Functionality : Any>(
    owner: PortCapability,
    key: Key,
    type: Type,
    val cardinality: Cardinality = Cardinality.One,
    val partition: String = "",
    val strictKey: Boolean = false,
) : Port<Functionality>(owner, key, type), AutoCloseable {
    private val linked = atomic(Linked<Functionality>(emptyList()))
    private val closed = atomic(false)

    val isClosed: Boolean
        get() = closed.value

    /** The implementation calls go to: the best-ranked provider, or `null` while nothing is connected. */
    val impl: Functionality?
        get() = linked.value.active

    /** The edge to the best-ranked provider. Standby edges of a [Cardinality.One] port rank behind it. */
    val edge: Edge<Functionality>?
        get() = linked.value.edges.firstOrNull()

    /** Every edge, best-ranked first. */
    val edges: List<Edge<Functionality>>
        get() = linked.value.edges

    /** Every connected implementation, best-ranked first: the fan-in view of a [Cardinality.Many] port. */
    fun all(): List<Functionality> = linked.value.edges.map { it.provider.impl }

    override fun isConnected() = linked.value.edges.isNotEmpty()

    open fun edgeTo(provider: ProviderPort<Functionality>): Edge<Functionality> =
        Edge(owner, this, provider.owner, provider)

    /** True when [provider] may serve this port: same contract, same partition, and not closed. */
    fun admits(provider: ProviderPort<*>): Boolean =
        !provider.isClosed && provider.type == type && provider.offer.partition == partition

    /**
     * Key compatibility for automatic wiring and dynamic rebinding:
     * - [strictKey] ports require exact `provider.key == key`.
     * - Non-strict ports prefer exact key matches in `WiringPass.Keyed` and allow type/partition
     *   fallback in `WiringPass.Any`.
     */
    fun admitsKey(provider: ProviderPort<*>): Boolean = !strictKey || provider.key == key

    @JsName("target")
    @Suppress("NOTHING_TO_INLINE")
    inline operator fun invoke(): Functionality =
        impl ?: error("Can't invoke functions through unconnected ports. ${toString()}")

    /**
     * K1 — the call crosses the port here, so this is where it can be observed or altered.
     * Deliberately not `inline`: an inlined body leaves no frame to wrap. When nothing is
     * attached the cost is one volatile read.
     */
    @Suppress("UNCHECKED_CAST")
    operator fun <R> invoke(fn: Functionality.() -> R): R {
        val current = linked.value
        val target = current.active ?: error("Can't invoke functions through unconnected ports. ${toString()}")
        val chain = interceptorChain() ?: return fn(target)
        return runInterceptors(chain, PortInvocation(this, current.edges.firstOrNull())) { fn(target) } as R
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <R> suspended(fn: suspend Functionality.() -> R): R {
        val current = linked.value
        val target = current.active ?: error("Can't invoke functions through unconnected ports. ${toString()}")
        val chain = interceptorChain() ?: return fn(target)
        return runInterceptorsSuspend(chain, PortInvocation(this, current.edges.firstOrNull())) { fn(target) } as R
    }

    internal fun link(edge: Edge<Functionality>) {
        linked.update { current ->
            require(current.edges.none { it.provider === edge.provider }) {
                "$this is already connected to ${edge.provider}"
            }
            Linked((current.edges + edge).sortedWith(EdgeRanking))
        }
    }

    /** Removes only the edge to [provider]; an edge to any other provider, active or standby, stays. */
    internal fun unlink(provider: ProviderPort<Functionality>): Edge<Functionality>? {
        var removed: Edge<Functionality>? = null
        linked.update { current ->
            removed = current.edges.firstOrNull { it.provider === provider }
            removed?.let { found -> Linked(current.edges.filterNot { it === found }) } ?: current
        }
        return removed
    }

    internal fun rerank() {
        linked.update { current -> Linked(current.edges.sortedWith(EdgeRanking)) }
    }

    internal fun refresh() {
        linked.update { current ->
            val top = current.edges.firstOrNull()?.provider?.impl
            if (top === current.active) current else Linked(current.edges, top)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        linked.value.edges.forEach { disconnectInternal(this, it.provider) }
    }

    override fun toString(): String {
        val connectionState = if (isConnected()) "Connected -> ${edge?.id}" else "Unconnected"
        return "${super.toString()} $connectionState"
    }
}

@Suppress("UNCHECKED_CAST")
fun <Functionality : Any> PortCapability.registerConsumer(
    key: Key,
    type: Type,
    port: () -> ConsumerPort<Functionality> = { ConsumerPort(this, key, type) },
): ConsumerPort<Functionality> {
    val registration = consumerPorts.putIfAbsent(type, key) { port() as ConsumerPort<Any> }
    val resolved = registration.value as ConsumerPort<Functionality>
    if (registration.created) emit(PortEvent.Created(resolved))
    return resolved
}

/** Registers a consumer that takes [cardinality] providers offered in [partition]. */
fun <Functionality : Any> PortCapability.registerConsumer(
    key: Key,
    type: Type,
    cardinality: Cardinality,
    partition: String = "",
    strictKey: Boolean = false,
): ConsumerPort<Functionality> {
    val port = registerConsumer<Functionality>(key, type) {
        ConsumerPort(this, key, type, cardinality, partition, strictKey)
    }
    require(port.cardinality == cardinality && port.partition == partition && port.strictKey == strictKey) {
        "Consumer key='${key.key}' type='${type.type}' is declared as ${port.cardinality} in '${port.partition}'"
    }
    return port
}

@Suppress("UNCHECKED_CAST")
fun <Functionality : Any> PortCapability.getConsumer(key: Key, type: Type): ConsumerPort<Functionality>? =
    consumerPorts.get(type, key) as? ConsumerPort<Functionality>

inline fun <reified Functionality : Any> PortCapability.registerConsumer(
    key: String = "",
): ConsumerPort<Functionality> = registerConsumer(Key(key), Type<Functionality>())

inline fun <reified Functionality : Any> PortCapability.consumes(
    name: String? = null,
    partition: String = "",
    strictKey: Boolean = false,
) = consumerDelegate<Functionality>(name, Type<Functionality>(), Cardinality.One, partition, strictKey)

/** A port that takes the best-ranked provider in [partition] when there is one, and stays empty otherwise. */
inline fun <reified Functionality : Any> PortCapability.consumesOptional(
    name: String? = null,
    partition: String = "",
    strictKey: Boolean = false,
) = consumerDelegate<Functionality>(name, Type<Functionality>(), Cardinality.Optional, partition, strictKey)

/** A fan-in port that takes every provider offered in [partition], best-ranked first. */
inline fun <reified Functionality : Any> PortCapability.consumesAll(
    name: String? = null,
    partition: String = "",
    strictKey: Boolean = false,
) = consumerDelegate<Functionality>(name, Type<Functionality>(), Cardinality.Many, partition, strictKey)

@PublishedApi
internal fun <Functionality : Any> PortCapability.consumerDelegate(
    name: String?,
    type: Type,
    cardinality: Cardinality,
    partition: String,
    strictKey: Boolean = false,
) = PropertyDelegateProvider<PortCapability, PortDelegate<ConsumerPort<Functionality>>> { thisRef, property ->
    val key = Key(name ?: property.name)
    val port = if (cardinality == Cardinality.One && partition.isEmpty() && !strictKey) {
        thisRef.registerConsumer<Functionality>(key, type)
    } else {
        thisRef.registerConsumer<Functionality>(key, type, cardinality, partition, strictKey)
    }
    PortDelegate { _, _ -> port }
}

inline fun <reified Functionality : Any> PortCapability.getConsumer(key: String = ""): ConsumerPort<Functionality>? =
    getConsumer(Key(key), Type<Functionality>())
