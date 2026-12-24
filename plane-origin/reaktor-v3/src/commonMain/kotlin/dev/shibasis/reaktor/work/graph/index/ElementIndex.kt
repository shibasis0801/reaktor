package dev.shibasis.reaktor.work.graph.index

import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Family
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.family
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlin.reflect.KClass

internal class ElementIndex(
    private val types: PersistentMap<KClass<out Element>, PersistentSet<WorkId>> = persistentHashMapOf(),
    private val addresses: PersistentMap<String, PersistentSet<WorkId>> = persistentHashMapOf(),
    private val families: PersistentMap<Family, PersistentSet<WorkId>> = persistentHashMapOf(),
    private val children: PersistentMap<Pair<WorkId, String>, PersistentSet<WorkId>> = persistentHashMapOf(),
    private val schemes: PersistentMap<String, PersistentSet<WorkId>> = persistentHashMapOf(),
) {
    fun ids(type: KClass<out Element>): Set<WorkId> = types[type].orEmpty()
    fun family(family: Family): Set<WorkId> = families[family].orEmpty()
    fun address(address: String): Set<WorkId> = addresses[address].orEmpty()
    fun scopes(parent: WorkId, name: String): Set<WorkId> = children[parent to name].orEmpty()

    private fun Element?.scopeKey() = (this as? Scope)?.let { scope -> scope.parent?.let { it to scope.name } }

    fun scheme(scheme: String): Set<WorkId> = schemes[scheme].orEmpty()

    fun replace(id: WorkId, before: Element?, after: Element?): ElementIndex {
        val oldAddress = (before as? Subject)?.address
        val newAddress = (after as? Subject)?.address
        return ElementIndex(
            types.move(id, before?.let { it::class }, after?.let { it::class }),
            addresses.move(id, oldAddress, newAddress),
            families.move(id, before?.family, after?.family),
            children.move(id, before.scopeKey(), after.scopeKey()),
            schemes.move(id, oldAddress?.substringBefore(':'), newAddress?.substringBefore(':')),
        )
    }

    private fun <K> PersistentMap<K, PersistentSet<WorkId>>.move(
        id: WorkId,
        before: K?,
        after: K?,
    ): PersistentMap<K, PersistentSet<WorkId>> {
        if (before == after) return this
        val remaining = before?.let { get(it)?.remove(id) }
        val removed = when {
            before == null || remaining == null -> this
            remaining.isEmpty() -> remove(before)
            else -> put(before, remaining)
        }
        return if (after == null) removed else removed.put(after, (removed[after] ?: persistentHashSetOf()).add(id))
    }
}
