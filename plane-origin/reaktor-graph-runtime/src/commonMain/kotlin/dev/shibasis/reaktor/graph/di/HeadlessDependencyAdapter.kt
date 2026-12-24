@file:Suppress("UNCHECKED_CAST")

package dev.shibasis.reaktor.graph.di

import kotlinx.atomicfu.atomic
import kotlin.reflect.KClass

/**
 * Lock-free, Koin-free [DependencyAdapter] allowing [dev.shibasis.reaktor.graph.core.Graph]
 * instances to construct, wire, and tear down headlessly without global framework bootstrap.
 */
class HeadlessDependencyAdapter : DependencyAdapter<Unit>(Unit) {
    private data class BindingKey(val type: KClass<*>, val qualifier: String?)

    private sealed interface Binding {
        data class Instance(val value: Any) : Binding
        data class Factory(val create: DependencyScopeCapability.() -> Any) : Binding
        class Singleton(val create: DependencyScopeCapability.() -> Any) : Binding {
            private val cached = atomic<Any?>(null)

            fun resolve(scope: DependencyScopeCapability): Any {
                cached.value?.let { return it }
                val built = scope.create()
                return if (cached.compareAndSet(null, built)) built else cached.value ?: built
            }
        }
    }

    private class HeadlessScope(
        override val id: String,
        private val parent: DependencyScopeCapability?,
    ) : DependencyScopeCapability {
        private val bindings = atomic<Map<BindingKey, Binding>>(emptyMap())
        private val closed = atomic(false)

        fun put(key: BindingKey, binding: Binding) {
            check(!closed.value) { "Headless DI scope '$id' is closed" }
            while (true) {
                val current = bindings.value
                if (bindings.compareAndSet(current, current + (key to binding))) return
            }
        }

        override fun <T : Any> get(
            type: KClass<T>,
            qualifier: String?,
            parameters: Map<String, Any?>,
        ): T {
            val key = BindingKey(type, qualifier)
            val binding = bindings.value[key]
            if (binding != null) {
                val resolved = when (binding) {
                    is Binding.Instance -> binding.value
                    is Binding.Factory -> binding.create(this)
                    is Binding.Singleton -> binding.resolve(this)
                }
                return resolved as T
            }
            if (parent != null) return parent.get(type, qualifier, parameters)
            throw NoSuchElementException(
                "No headless DI binding for ${type.simpleName} (qualifier=$qualifier) in scope '$id'",
            )
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            bindings.value = emptyMap()
        }
    }

    override fun createScope(
        id: String,
        parent: DependencyScopeCapability?,
        configure: ScopeBuilder.() -> Unit,
    ): DependencyScopeCapability {
        val scope = HeadlessScope(id, parent)
        val builder = object : ScopeBuilder {
            override fun <T : Any> factory(
                type: KClass<T>,
                qualifier: String?,
                definition: DependencyScopeCapability.() -> T,
            ) {
                scope.put(BindingKey(type, qualifier), Binding.Factory(definition))
            }

            override fun <T : Any> singleton(
                type: KClass<T>,
                qualifier: String?,
                definition: DependencyScopeCapability.() -> T,
            ) {
                scope.put(BindingKey(type, qualifier), Binding.Singleton(definition))
            }
        }
        builder.configure()
        return scope
    }

    override fun closeScope(scope: DependencyScopeCapability) {
        scope.close()
    }

    override fun <T : Any> get(
        scope: DependencyScopeCapability,
        type: KClass<T>,
        qualifier: String?,
        parameters: Map<String, Any?>,
    ): T = scope.get(type, qualifier, parameters)

    override fun <T : Any> register(
        scope: DependencyScopeCapability,
        instance: T,
        type: KClass<T>,
        qualifier: String?,
    ) {
        val headless = requireNotNull(scope as? HeadlessScope) {
            "Scope '$scope' does not belong to HeadlessDependencyAdapter"
        }
        headless.put(BindingKey(type, qualifier), Binding.Instance(instance))
    }
}
