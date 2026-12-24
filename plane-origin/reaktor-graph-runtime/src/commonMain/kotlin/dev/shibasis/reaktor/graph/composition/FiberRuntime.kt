package dev.shibasis.reaktor.graph.composition

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Inertial reactive runtime realizing Cordis's nine-rule dynamic composition calculus over
 * structurally fingerprinted Reaktor keys, Verse transactional scopes, and delimiter realms.
 */
class FiberRuntime(
    private val scope: CoroutineScope,
) {
    private val fibers = LinkedHashMap<String, FiberHandle>()
    private var nextId = 1L
    private var nextDelimiter = 1L

    val activeFiberIds: Set<String>
        get() = fibers.values.filter { it.phase == FiberPhase.Active }.mapTo(LinkedHashSet()) { it.id }

    val allFibers: Collection<FiberHandle>
        get() = fibers.values.toList()

    fun fiber(id: String): FiberHandle? = fibers[id]

    /**
     * Inserts a fiber (`O-Insert`) after verifying parent presence, per-realm provision
     * disjointness, fingerprint consistency, and acyclicity of the precedence DAG (`≺`).
     */
    fun insert(
        component: FiberComponent,
        parentId: String? = null,
        isolation: IsolationTable = IsolationTable(),
        interception: InterceptionTable = InterceptionTable(),
    ): FiberHandle {
        if (parentId != null) {
            require(parentId in fibers) { "Unknown parent fiber '$parentId'" }
        }
        validateProvisions(component, isolation)
        val id = "${component.name}#${nextId++}"
        val handle = FiberHandle(id, parentId, component, isolation, interception)
        fibers[id] = handle
        try {
            validateAcyclicPrecedence()
        } catch (error: Throwable) {
            fibers.remove(id)
            throw error
        }
        refresh(handle)
        return handle
    }

    /**
     * Marks a fiber retired (`O-Retire`) and drives inertial deactivation and dependent drain.
     */
    fun retire(fiberId: String) {
        val handle = fibers[fiberId] ?: return
        if (handle.retired) return
        handle.retired = true
        refresh(handle)
    }

    /**
     * Removes a retired, inactive, childless fiber with an empty binding table (`O-Remove`).
     */
    fun remove(fiberId: String): Boolean {
        val handle = fibers[fiberId] ?: return false
        val hasChildren = fibers.values.any { it.parentId == fiberId }
        val removable = handle.retired &&
            handle.phase == FiberPhase.Inactive &&
            handle.ownedBindings.isEmpty() &&
            !hasChildren
        if (!removable) return false
        fibers.remove(fiberId)
        return true
    }

    /**
     * Updates interception metadata in place with zero fiber reload (Cordis Definition 27).
     */
    fun <V : Any, M : Any> intercept(
        fiberId: String,
        key: CoeffectKey<V, M>,
        metadata: M,
    ) {
        require(fiberId in fibers) { "Unknown fiber '$fiberId'" }
        for (node in subtreeOf(fiberId)) {
            node.interception = node.interception.intercept(key, metadata)
        }
    }

    /**
     * Reassigns isolation realms using Cordis Algorithm 7 delimiter tags so only dependents
     * whose provider separation actually changed are refreshed.
     */
    fun reassignRealm(
        fiberId: String,
        key: CoeffectKey<*, *>,
        newRealm: RealmId,
    ) {
        val root = requireNotNull(fibers[fiberId]) { "Unknown fiber '$fiberId'" }
        val oldRealm = root.isolation.realmOf(key)
        if (oldRealm == newRealm) return
        val delimiter = nextDelimiter++
        val subtree = subtreeOf(fiberId)
        val provider = activeProviderFor(key, oldRealm)
        val providerMoves = provider != null && provider in subtree
        for (node in subtree) {
            node.isolation = node.isolation.isolate(key, newRealm).withDelimiter(key, delimiter)
            if (node === provider) moveOwnedBindingRealm(node, key, newRealm)
        }
        val affected = fibers.values.filter { candidate ->
            val realm = candidate.isolation.realmOf(key)
            val inMovedRange = realm == oldRealm || realm == newRealm
            val candidateMoves = candidate.isolation.delimiters[key] == delimiter
            inMovedRange && (candidateMoves != providerMoves) && key in candidate.component.inject
        }
        affected.forEach(::refresh)
    }

    /**
     * Transactional hot swap (Cordis Algorithms 8–10): replaces [fiberId] with [replacement];
     * if [replacement] enters [FiberPhase.Failed], rolls back to the previous component.
     */
    suspend fun hotSwap(fiberId: String, replacement: FiberComponent): FiberHandle {
        val previous = requireNotNull(fibers[fiberId]) { "Unknown fiber '$fiberId'" }
        val savedParent = previous.parentId
        val savedIsolation = previous.isolation
        val savedInterception = previous.interception
        val savedComponent = previous.component
        retireAndRemove(fiberId)
        val candidate = insert(replacement, savedParent, savedIsolation, savedInterception)
        quiesce()
        if (candidate.phase != FiberPhase.Failed) return candidate
        val failure = (candidate.state.value as FiberState.Failed).cause
        retireAndRemove(candidate.id)
        insert(savedComponent, savedParent, savedIsolation, savedInterception)
        quiesce()
        throw failure
    }

    /**
     * Awaits completion of all in-flight inertial transitions until the runtime quiesces.
     */
    suspend fun quiesce() {
        while (true) {
            val running = fibers.values.mapNotNull { it.inertia }
            if (running.isEmpty()) break
            running.forEach { it.join() }
        }
    }

    internal fun installOwnedBinding(handle: FiberHandle, binding: ProviderBinding<*, *>) {
        handle.ownedBindings[binding.key] = binding
    }

    internal fun removeOwnedBinding(handle: FiberHandle, key: CoeffectKey<*, *>) {
        handle.ownedBindings.remove(key)
    }

    private suspend fun retireAndRemove(fiberId: String) {
        retire(fiberId)
        quiesce()
        remove(fiberId)
    }

    private fun refresh(handle: FiberHandle) {
        if (handle.phase == FiberPhase.Failed) return
        val nextTarget = computeTarget(handle)
        if (nextTarget == handle.target && handle.phase != FiberPhase.Inactive) return
        handle.target = nextTarget
        if (handle.inertia != null) return
        if (nextTarget != null && handle.phase == FiberPhase.Inactive) {
            startActivation(handle, nextTarget)
        } else if (handle.phase == FiberPhase.Active && nextTarget != activeTargetOf(handle)) {
            startDeactivation(handle, nextTarget)
        }
    }

    private fun startActivation(handle: FiberHandle, initialTarget: ResolutionTarget) {
        val committed = resolveCommittedView(initialTarget)
        handle.transitionState(FiberState.Activating(initialTarget, committed))
        handle.inertia = scope.launch { runActivation(handle, initialTarget, committed) }
    }

    private suspend fun runActivation(
        handle: FiberHandle,
        initialTarget: ResolutionTarget,
        committed: CommittedView,
    ) {
        val accumulator = EffectAccumulator()
        handle.accumulator = accumulator
        val effectScope = EffectScope(accumulator) { handle.target == initialTarget && !handle.retired }
        val context = FiberContext(this, handle, effectScope)
        val error = runCatchingCancellable { handle.component.apply.invoke(context) }.exceptionOrNull()
        if (error != null && error !is ActivationDiverted) {
            handleActivationFailure(handle, committed, error)
            return
        }
        if (handle.target == initialTarget && !handle.retired && error == null) {
            handle.transitionState(FiberState.Active(committed))
            handle.inertia = null
            notifyDependentsOf(handle)
            return
        }
        handle.transitionState(FiberState.Deactivating(committed, handle.target))
        runDeactivation(handle)
    }

    private suspend fun handleActivationFailure(
        handle: FiberHandle,
        committed: CommittedView,
        error: Throwable,
    ) {
        handle.transitionState(FiberState.Deactivating(committed, pendingTarget = null))
        drainDependentsOf(handle)
        runCatchingCancellable { handle.accumulator.revertAll() }
        handle.accumulator = EffectAccumulator()
        handle.target = null
        handle.transitionState(FiberState.Failed(error))
        handle.inertia = null
    }

    private fun startDeactivation(handle: FiberHandle, nextTarget: ResolutionTarget?) {
        val committed = handle.state.value.committedOrNull ?: CommittedView.Empty
        handle.transitionState(FiberState.Deactivating(committed, nextTarget))
        handle.inertia = scope.launch { runDeactivation(handle) }
    }

    private suspend fun runDeactivation(handle: FiberHandle) {
        drainDependentsOf(handle)
        val revertError = runCatchingCancellable { handle.accumulator.revertAll() }.exceptionOrNull()
        handle.accumulator = EffectAccumulator()
        if (revertError != null) {
            handle.target = null
            handle.transitionState(FiberState.Failed(revertError))
            handle.inertia = null
            return
        }
        handle.transitionState(FiberState.Inactive)
        val nextTarget = computeTarget(handle)
        handle.target = nextTarget
        if (nextTarget != null && !handle.retired) {
            val committed = resolveCommittedView(nextTarget)
            handle.transitionState(FiberState.Activating(nextTarget, committed))
            runActivation(handle, nextTarget, committed)
            return
        }
        handle.inertia = null
    }

    private suspend fun drainDependentsOf(provider: FiberHandle) {
        val affected = notifyDependentsOf(provider)
        while (true) {
            val relying = fibers.values.filter { other ->
                other.id != provider.id &&
                    other.state.value.isInstalled &&
                    other.state.value.committedOrNull?.resolvesTo(provider.id) == true
            }
            if (relying.isEmpty()) break
            val jobs = (relying + affected).mapNotNull { it.inertia }.filter { !it.isCompleted }.distinct()
            if (jobs.isEmpty()) break
            jobs.forEach { it.join() }
        }
    }

    private fun notifyDependentsOf(provider: FiberHandle): List<FiberHandle> {
        val keys = provider.component.provide
        if (keys.isEmpty()) return emptyList()
        val affected = fibers.values.filter { other ->
            other.id != provider.id && other.component.inject.any { key -> key in keys }
        }
        affected.forEach(::refresh)
        return affected
    }

    private fun computeTarget(handle: FiberHandle): ResolutionTarget? {
        if (handle.retired) return null
        val resolved = LinkedHashMap<CoeffectKey<*, *>, String>()
        for (key in handle.component.inject) {
            val provider = activeProviderFor(key, handle.isolation.realmOf(key)) ?: return null
            resolved[key] = provider.id
        }
        return ResolutionTarget(resolved)
    }

    private fun activeTargetOf(handle: FiberHandle): ResolutionTarget? {
        val committed = handle.state.value.committedOrNull ?: return null
        return ResolutionTarget(committed.providerIdsByKey)
    }

    private fun resolveCommittedView(target: ResolutionTarget): CommittedView {
        val map = LinkedHashMap<CoeffectKey<*, *>, ProviderBinding<*, *>>()
        for ((key, providerId) in target.providers) {
            val provider = checkNotNull(fibers[providerId]) { "Missing provider '$providerId'" }
            val binding = checkNotNull(provider.ownedBindings[key]) {
                "Provider '$providerId' has not installed '${key.name}'"
            }
            map[key] = binding
        }
        return CommittedView(map)
    }

    private fun activeProviderFor(key: CoeffectKey<*, *>, realm: RealmId): FiberHandle? =
        fibers.values.firstOrNull { candidate ->
            candidate.phase == FiberPhase.Active && candidate.ownedBindings[key]?.realm == realm
        }

    private fun validateProvisions(component: FiberComponent, isolation: IsolationTable) {
        for (key in component.provide) {
            val realm = isolation.realmOf(key)
            for (existing in fibers.values) {
                val conflict = existing.component.provide.firstOrNull { existingKey ->
                    existingKey.name == key.name && existing.isolation.realmOf(existingKey) == realm
                } ?: continue
                require(conflict.fingerprint == key.fingerprint) {
                    "Contract fingerprint mismatch for '${key.name}': '${conflict.fingerprint}' vs '${key.fingerprint}'"
                }
                throw IllegalStateException("Provision conflict for '${key.name}' in realm '${realm.id}'")
            }
        }
    }

    private fun validateAcyclicPrecedence() {
        val visiting = HashSet<String>()
        val visited = HashSet<String>()
        for (id in fibers.keys) {
            if (id !in visited) dfsCheckCycle(id, visiting, visited)
        }
    }

    private fun dfsCheckCycle(id: String, visiting: MutableSet<String>, visited: MutableSet<String>) {
        visiting += id
        val node = fibers[id] ?: return
        for (other in fibers.values) {
            if (other.id == id || !precedes(node, other)) continue
            require(other.id !in visiting) {
                "Cyclic coeffect dependency detected between '${node.id}' and '${other.id}'"
            }
            if (other.id !in visited) dfsCheckCycle(other.id, visiting, visited)
        }
        visiting -= id
        visited += id
    }

    private fun precedes(provider: FiberHandle, consumer: FiberHandle): Boolean =
        provider.component.provide.any { provided ->
            provided in consumer.component.inject &&
                provider.isolation.realmOf(provided) == consumer.isolation.realmOf(provided)
        }

    private fun subtreeOf(rootId: String): Set<FiberHandle> {
        val result = LinkedHashSet<FiberHandle>()
        val queue = ArrayDeque<String>()
        queue.add(rootId)
        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            val handle = fibers[currentId] ?: continue
            if (result.add(handle)) {
                fibers.values.filter { it.parentId == currentId }.forEach { queue.add(it.id) }
            }
        }
        return result
    }

    private fun moveOwnedBindingRealm(handle: FiberHandle, key: CoeffectKey<*, *>, newRealm: RealmId) {
        val current = handle.ownedBindings[key] ?: return
        handle.ownedBindings[key] = current.copy(realm = newRealm)
    }
}
