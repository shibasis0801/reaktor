package dev.shibasis.reaktor.core.structs

import dev.shibasis.reaktor.core.time.Clock
import dev.shibasis.reaktor.core.time.SystemClock
import kotlin.time.Duration

/**
 * Bounded LRU cache with per-entry time-to-live expiration.
 *
 * Evicts the least-recently-accessed entry when [maxEntries] is exceeded and discards expired
 * entries lazily on read/write.
 */
class TtlLruCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val ttl: Duration,
    private val clock: Clock = SystemClock,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive, got $maxEntries" }
        require(!ttl.isNegative()) { "ttl must be non-negative, got $ttl" }
    }

    private data class Entry<V>(
        val value: V,
        val expiresAtMillis: Long,
    )

    private val entries = LinkedHashMap<K, Entry<V>>()

    val size: Int
        get() {
            purgeExpired(clock.nowMillis())
            return entries.size
        }

    fun get(key: K): V? {
        val now = clock.nowMillis()
        val entry = entries.remove(key) ?: return null
        if (entry.expiresAtMillis <= now) return null
        entries[key] = entry
        return entry.value
    }

    fun put(key: K, value: V) {
        val now = clock.nowMillis()
        purgeExpired(now)
        entries.remove(key)
        val lifetime = ttl.inWholeMilliseconds
        val deadline = if (now > Long.MAX_VALUE - lifetime) Long.MAX_VALUE else now + lifetime
        entries[key] = Entry(value, deadline)
        while (entries.size > maxEntries) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    fun getOrPut(key: K, compute: () -> V): V {
        get(key)?.let { return it }
        val computed = compute()
        put(key, computed)
        return computed
    }

    fun remove(key: K): V? {
        val entry = entries.remove(key) ?: return null
        return entry.value.takeIf { entry.expiresAtMillis > clock.nowMillis() }
    }

    fun clear() {
        entries.clear()
    }

    private fun purgeExpired(now: Long) {
        val expiredKeys = entries.entries
            .filter { it.value.expiresAtMillis <= now }
            .map { it.key }
        expiredKeys.forEach(entries::remove)
    }
}
