package dev.shibasis.reaktor.portgraph.graph

import dev.shibasis.reaktor.portgraph.edge.Edge
import dev.shibasis.reaktor.portgraph.port.Cardinality
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.PortCapability
import dev.shibasis.reaktor.portgraph.port.PortEvent
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.offer
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.reflect.KClass

fun <C : Any> connect(consumerPort: ConsumerPort<C>, providerPort: ProviderPort<C>): Result<Edge<C>> {
    if (consumerPort.type != providerPort.type) {
        val error = "Incompatible ports: consumer -> ${consumerPort.type}, provider -> ${providerPort.type}"
        return Result.failure(IllegalArgumentException(error))
    }

    if (!consumerPort.admits(providerPort)) {
        val error = "$providerPort is offered in '${providerPort.offer.partition}', not '${consumerPort.partition}'"
        return Result.failure(IllegalArgumentException(error))
    }

    if (consumerPort.strictKey && consumerPort.key != providerPort.key) {
        val error = "Strict key mismatch: consumer='${consumerPort.key.key}', provider='${providerPort.key.key}'"
        return Result.failure(IllegalArgumentException(error))
    }

    if (consumerPort.cardinality != Cardinality.Many && consumerPort.isConnected()) {
        val error = "Consumer is already connected, $consumerPort"
        return Result.failure(IllegalStateException(error))
    }

    return runCatching { consumerPort.edgeTo(providerPort) }
}

/** Connects [consumerPort] to [providerPort] requiring exact key equality in addition to contract and partition. */
fun <C : Any> connectStrict(consumerPort: ConsumerPort<C>, providerPort: ProviderPort<C>): Result<Edge<C>> {
    if (consumerPort.key != providerPort.key) {
        val error = "Key mismatch: consumer='${consumerPort.key.key}', provider='${providerPort.key.key}'"
        return Result.failure(IllegalArgumentException(error))
    }
    return connect(consumerPort, providerPort)
}

/**
 * Connects [providerPort] to [consumerPort] in rank order, alongside whatever it already has.
 *
 * For a [Cardinality.Many] port this is one more member of the fan-in. For a [Cardinality.One] or
 * [Cardinality.Optional] port the provider joins as the active edge when it outranks the current
 * one and as a standby otherwise, so closing the winner falls back to it. Connecting the same pair
 * twice is a no-op that returns the existing edge.
 */
fun <C : Any> connectRanked(consumerPort: ConsumerPort<C>, providerPort: ProviderPort<C>): Result<Edge<C>> {
    consumerPort.edges.firstOrNull { it.provider === providerPort }?.let { return Result.success(it) }
    if (!consumerPort.admits(providerPort)) {
        val error = "$providerPort cannot serve $consumerPort: a different contract or partition"
        return Result.failure(IllegalArgumentException(error))
    }
    if (consumerPort.strictKey && consumerPort.key != providerPort.key) {
        val error = "Strict key mismatch: consumer='${consumerPort.key.key}', provider='${providerPort.key.key}'"
        return Result.failure(IllegalArgumentException(error))
    }
    return runCatching { consumerPort.edgeTo(providerPort) }
}

/**
 * Atomically rebinds [consumerPort] to [replacement] with zero unconnected window: attaches the
 * replacement edge first, then unlinks every previous provider edge.
 */
fun <C : Any> rebind(consumerPort: ConsumerPort<C>, replacement: ProviderPort<C>): Result<Edge<C>> {
    val prior = consumerPort.edges.map { it.provider }.filter { it !== replacement }
    val attached = connectRanked(consumerPort, replacement)
    if (attached.isSuccess) {
        prior.forEach { old -> disconnectInternal(consumerPort, old) }
    }
    return attached
}

fun <C : Any> connect(providerPort: ProviderPort<C>, consumerPort: ConsumerPort<C>) =
    connect(consumerPort, providerPort)

@JsExport
@JsName("connectPort")
fun connectPort(consumerPort: ConsumerPort<Any>, providerPort: ProviderPort<Any>) =
    connect(consumerPort, providerPort)

@Suppress("UNCHECKED_CAST")
@JsName("connectPorts")
fun connect(
    consumers: Map<Key, ConsumerPort<Any>>,
    providers: Map<Key, ProviderPort<Any>>,
): Result<List<Edge<Any>>> {
    if (
        consumers.size == 1 && providers.size == 1 &&
        consumers.keys.first() == providers.keys.first() &&
        consumers.values.first().type == providers.values.first().type
    ) {
        return connect(consumers.values.first(), providers.values.first()).map { listOf(it) }
    }

    val failures = mutableListOf<String>()
    val edges = mutableListOf<Edge<Any>>()

    consumers.forEach { (key, consumerPort) ->
        val providerPort = providers[key]
        when {
            providerPort == null -> failures += "Missing provider for key='${key.key}' type='${consumerPort.type.type}'"
            consumerPort.type != providerPort.type -> failures +=
                "Type mismatch for key='${key.key}': " +
                "consumer='${consumerPort.type.type}' provider='${providerPort.type.type}'"
            else -> connect(consumerPort, providerPort)
                .onSuccess(edges::add)
                .onFailure { failures += it.message ?: "Failed to connect key='${key.key}'" }
        }
    }

    return if (failures.isEmpty()) {
        Result.success(edges)
    } else {
        Result.failure(IllegalStateException(failures.joinToString(separator = "\n")))
    }
}

private fun connectConsumerProvider(consumerNode: PortCapability, providerNode: PortCapability) {
    val consumers = consumerNode.consumerPorts.snapshot()
    val providers = providerNode.providerPorts.snapshot()
    consumers.keys.intersect(providers.keys)
        .forEach {
            connect(consumers[it] ?: mapOf(), providers[it] ?: mapOf()).getOrThrow()
        }
}

@JsExport
@JsName("connectNode")
fun connect(node1: PortCapability, node2: PortCapability) {
    connectConsumerProvider(node1, node2)
    connectConsumerProvider(node2, node1)
}

infix fun PortCapability.connectWith(other: PortCapability) = connect(this, other)

/**
 * Removes the edge between exactly these two ports. A consumer's edges to other providers — the
 * active one included when [providerPort] was a standby — are never touched, which is what keeps a
 * provider that leaves from taking an unrelated connection down with it.
 */
internal fun <C : Any> disconnectInternal(
    consumerPort: ConsumerPort<C>,
    providerPort: ProviderPort<C>,
) {
    val consumerSide = consumerPort.unlink(providerPort)
    val providerSide = providerPort.edges.remove(consumerPort)
    if (consumerSide == null && providerSide == null) return
    consumerPort.owner.emit(PortEvent.Disconnected(consumerPort, providerPort))
    providerPort.owner.emit(PortEvent.Disconnected(providerPort, consumerPort))
}

fun <C : Any> disconnect(consumerPort: ConsumerPort<C>, providerPort: ProviderPort<C>, kClass: KClass<C>) {
    disconnectInternal(consumerPort, providerPort)
}

inline fun <reified C : Any> disconnect(consumerPort: ConsumerPort<C>, providerPort: ProviderPort<C>) =
    disconnect(consumerPort, providerPort, C::class)

inline fun <reified C : Any> disconnect(providerPort: ProviderPort<C>, consumerPort: ConsumerPort<C>) =
    disconnect(consumerPort, providerPort)
