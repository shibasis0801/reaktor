package dev.shibasis.reaktor.graph.runtime

/**
 * Reference-counted keyed instance pool with bounded idle LRU eviction.
 *
 * Active entries (`refCount > 0`) are never evicted; idle entries beyond [maxIdleEntries] are
 * closed in least-recently-released order, preventing unbounded per-room/per-entity leaks.
 */
class KeyedNodePool<K : Any, V : Any>(
    private val maxIdleEntries: Int,
    private val create: (K) -> V,
    private val onEvict: (K, V) -> Unit = { _, _ -> },
) {
    init {
        require(maxIdleEntries >= 0) { "maxIdleEntries must be non-negative, got $maxIdleEntries" }
    }

    private data class Slot<V>(
        val value: V,
        var refCount: Int = 0,
    )

    private val slots = LinkedHashMap<K, Slot<V>>()
    private val idleOrder = LinkedHashSet<K>()

    val size: Int get() = slots.size

    fun acquire(key: K): V {
        val slot = slots.getOrPut(key) { Slot(create(key)) }
        slot.refCount += 1
        idleOrder.remove(key)
        return slot.value
    }

    fun release(key: K) {
        val slot = slots[key] ?: return
        slot.refCount = (slot.refCount - 1).coerceAtLeast(0)
        if (slot.refCount == 0) {
            idleOrder.remove(key)
            idleOrder.add(key)
            evictExcessIdle()
        }
    }

    fun clear() {
        val snapshot = slots.entries.toList()
        slots.clear()
        idleOrder.clear()
        snapshot.forEach { (key, slot) -> onEvict(key, slot.value) }
    }

    private fun evictExcessIdle() {
        while (idleOrder.size > maxIdleEntries) {
            val victimKey = idleOrder.firstOrNull() ?: break
            idleOrder.remove(victimKey)
            val removed = slots.remove(victimKey)
            if (removed != null) {
                onEvict(victimKey, removed.value)
            }
        }
    }
}
