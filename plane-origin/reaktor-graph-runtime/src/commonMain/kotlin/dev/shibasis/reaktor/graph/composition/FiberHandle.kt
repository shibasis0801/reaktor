package dev.shibasis.reaktor.graph.composition

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Declarative component triple `(inject, provide, apply)` over structurally fingerprinted keys.
 */
data class FiberComponent(
    val name: String,
    val inject: Set<CoeffectKey<*, *>> = emptySet(),
    val provide: Set<CoeffectKey<*, *>> = emptySet(),
    val effectProfile: EffectProfile = EffectProfile.Transactional,
    val apply: suspend FiberContext.() -> Unit,
)

/**
 * Handle identifying one instantiated fiber inside a [FiberRuntime].
 */
class FiberHandle internal constructor(
    val id: String,
    val parentId: String?,
    internal val component: FiberComponent,
    internal var isolation: IsolationTable,
    internal var interception: InterceptionTable,
) {
    private val _state = MutableStateFlow<FiberState>(FiberState.Inactive)
    val state: StateFlow<FiberState> = _state.asStateFlow()

    internal val ownedBindings = LinkedHashMap<CoeffectKey<*, *>, ProviderBinding<*, *>>()
    internal var accumulator: EffectAccumulator = EffectAccumulator()
    internal var retired: Boolean = false
    internal var target: ResolutionTarget? = null
    internal var inertia: Job? = null

    val phase: FiberPhase get() = _state.value.phase
    val isRetired: Boolean get() = retired

    internal fun transitionState(next: FiberState) {
        val currentPhase = _state.value.phase
        if (currentPhase != next.phase) {
            check(FiberLifecycle.allows(currentPhase, next.phase)) {
                "Illegal fiber phase transition for '$id': $currentPhase -> ${next.phase}"
            }
        }
        _state.value = next
    }
}

/**
 * Context handed to a fiber's `apply` iterator mediating every acquisition, provision,
 * dependency access and child instantiation through the owning [FiberRuntime].
 */
class FiberContext internal constructor(
    private val runtime: FiberRuntime,
    internal val handle: FiberHandle,
    val effects: EffectScope,
) {
    /**
     * Resolves a declared dependency through this fiber's frozen committed view (`ω_n`),
     * applying right-biased interception metadata (`σ(k)(d(k) ⊕_k ι(k))`).
     */
    fun <V : Any, M : Any> get(
        key: CoeffectKey<V, M>,
        componentMeta: M = key.emptyMeta,
    ): V {
        require(key in handle.component.inject) {
            "Undeclared coeffect access on '${handle.id}': '${key.name}'"
        }
        val committed = checkNotNull(handle.state.value.committedOrNull) {
            "Inactive coeffect access on '${handle.id}' (${handle.phase}): '${key.name}'"
        }
        val binding = checkNotNull(committed.bindingFor(key)) {
            "Missing committed binding for '${key.name}' on '${handle.id}'"
        }
        val effectiveMeta = handle.interception.effectiveMeta(key, componentMeta)
        return binding.resolve(effectiveMeta)
    }

    /**
     * Publishes a constant value at [key] as a revertible acquisition owned by this fiber.
     */
    suspend fun <V : Any> provide(
        key: CoeffectKey<V, Unit>,
        value: V,
    ): EffectInverse = provideWithMeta(key) { value }

    /**
     * Publishes a metadata-aware provider at [key] as a revertible acquisition owned by this fiber.
     */
    suspend fun <V : Any, M : Any> provideWithMeta(
        key: CoeffectKey<V, M>,
        resolver: (M) -> V,
    ): EffectInverse {
        require(key in handle.component.provide) {
            "Undeclared coeffect provision on '${handle.id}': '${key.name}'"
        }
        return effects.acquire {
            val realm = handle.isolation.realmOf(key)
            val binding = ProviderBinding(key, handle.id, realm, resolver)
            runtime.installOwnedBinding(handle, binding)
            EffectInverse { runtime.removeOwnedBinding(handle, key) }
        }
    }

    /**
     * Instantiates a child component as a revertible acquisition (`O-Insert` / `O-Retire`).
     */
    suspend fun use(
        child: FiberComponent,
        isolation: IsolationTable = handle.isolation,
        interception: InterceptionTable = handle.interception,
    ): FiberHandle {
        lateinit var childHandle: FiberHandle
        effects.acquire {
            childHandle = runtime.insert(child, handle.id, isolation, interception)
            EffectInverse { runtime.retire(childHandle.id) }
        }
        return childHandle
    }
}
