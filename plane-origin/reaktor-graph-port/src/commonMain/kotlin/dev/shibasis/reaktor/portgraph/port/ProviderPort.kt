package dev.shibasis.reaktor.portgraph.port

import dev.shibasis.reaktor.portgraph.graph.disconnectInternal
import dev.shibasis.reaktor.portgraph.port.Type.Companion.Type
import kotlinx.atomicfu.atomic
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.properties.PropertyDelegateProvider

@JsExport
open class ProviderPort<Functionality : Any>(
    owner: PortCapability,
    key: Key,
    type: Type,
    impl: Functionality,
    val edges: PortEdges<Functionality> = PortEdges(),
) : Port<Functionality>(owner, key, type), AutoCloseable {
    private val currentImpl = atomic(impl)
    private val closed = atomic(false)

    val impl: Functionality
        get() = currentImpl.value

    val isClosed: Boolean
        get() = closed.value

    @JsName("create")
    constructor(owner: PortCapability, key: String, impl: Functionality) :
        this(owner, Key(key), Type(impl), impl)

    override fun isConnected() = edges.isNotEmpty()

    @JsName("target")
    @Suppress("NOTHING_TO_INLINE")
    inline operator fun invoke(): Functionality = impl

    /**
     * Atomically replaces the active implementation and refreshes every connected consumer snapshot
     * in-place without disconnecting edges or introducing an empty window.
     */
    fun update(next: Functionality): Functionality {
        check(!closed.value) { "Cannot update closed provider $this" }
        val previous = currentImpl.getAndSet(next)
        if (previous !== next) edges.keys.forEach { it.refresh() }
        return previous
    }

    /** Atomically replaces [expected] with [next] if it is still the active implementation. */
    fun compareAndSet(expected: Functionality, next: Functionality): Boolean {
        check(!closed.value) { "Cannot update closed provider $this" }
        if (!currentImpl.compareAndSet(expected, next)) return false
        if (expected !== next) edges.keys.forEach { it.refresh() }
        return true
    }

    /** K1 — see [ConsumerPort.invoke]. */
    @Suppress("UNCHECKED_CAST")
    operator fun <R> invoke(fn: Functionality.() -> R): R {
        val target = currentImpl.value
        val chain = interceptorChain() ?: return fn(target)
        return runInterceptors(chain, PortInvocation(this)) { fn(target) } as R
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <R> suspended(fn: suspend Functionality.() -> R): R {
        val target = currentImpl.value
        val chain = interceptorChain() ?: return fn(target)
        return runInterceptorsSuspend(chain, PortInvocation(this)) { fn(target) } as R
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        edges.keys.toList().forEach { consumer ->
            disconnectInternal(consumer, this)
        }
        edges.clear()
    }

    override fun toString(): String = "${super.toString()} Consumers=${edges.size}"
}

@Suppress("UNCHECKED_CAST")
fun <Functionality : Any> PortCapability.registerProvider(
    key: Key,
    type: Type,
    impl: Functionality,
): ProviderPort<Functionality> {
    val registration = providerPorts.putIfAbsent(type, key) { ProviderPort(this, key, type, impl) as ProviderPort<Any> }
    val port = registration.value as ProviderPort<Functionality>
    require(port.impl === impl) {
        "Provider already registered for key='${key.key}' type='${type.type}' with a different implementation."
    }
    if (registration.created) emit(PortEvent.Created(port))
    return port
}

@Suppress("UNCHECKED_CAST")
fun <Functionality : Any> PortCapability.getProvider(key: Key, type: Type): ProviderPort<Functionality>? =
    providerPorts.get(type, key) as? ProviderPort<Functionality>

inline fun <reified Functionality : Any> PortCapability.registerProvider(
    key: String = "",
    impl: Functionality,
): ProviderPort<Functionality> = registerProvider(Key(key), Type<Functionality>(), impl)

inline fun <reified Functionality : Any> PortCapability.provides(impl: Functionality, name: String? = null) =
    PropertyDelegateProvider<PortCapability, PortDelegate<ProviderPort<Functionality>>> { thisRef, property ->
        val port = thisRef.registerProvider(name ?: property.name, impl)
        PortDelegate { _, _ -> port }
    }

inline fun <reified Functionality : Any> PortCapability.getProvider(key: String = ""): ProviderPort<Functionality>? =
    getProvider(Key(key), Type<Functionality>())
