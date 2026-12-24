@file:OptIn(ExperimentalAtomicApi::class)
package dev.shibasis.reaktor.core.structs

import kotlin.concurrent.atomics.*
import kotlin.math.max

// ─────────────────────────────────────────────────────────────────
// StripedCounter — sharded atomic counter to reduce write contention
// (Chapter 12, Herlihy & Shavit: Counting Networks)
//
// Callers provide a hash hint for stripe selection, avoiding any
// shared state on the selection path itself. On platforms with real
// thread IDs (JVM, Native), the hint should incorporate the thread
// identity; on all platforms, the key's hash works well since
// concurrent writers with different keys naturally disperse.
// ─────────────────────────────────────────────────────────────────

class StripedCounter(private val stripes: Int = 16) {
    init {
        require(stripes > 0 && stripes and (stripes - 1) == 0) {
            "Stripe count must be a power of 2"
        }
    }

    private val counts = Array(stripes) { AtomicLong(0L) }
    private val mask = stripes - 1

    fun increment(hint: Int) {
        counts[hint and mask].addAndFetch(1L)
    }

    fun decrement(hint: Int) {
        counts[hint and mask].addAndFetch(-1L)
    }

    fun sum(): Long {
        var s = 0L
        for (c in counts) s += c.load()
        return s
    }
}


// ─────────────────────────────────────────────────────────────────
// ConcurrentHashMap — atomic open-addressing, incremental resize
//
// Key design from "The Art of Multiprocessor Programming":
// - Chapter 13: Concurrent hashing, incremental resize
// - Chapter 9: Lock-free list techniques (marked deletion)
// - Chapter 7: Backoff under contention
// - Chapter 10: ABA avoidance via immutable entries
// - Chapter 3: Linearizability of single-key ops
//
// Inspired by Cliff Click's NonBlockingHashMap and Go sync.Map.
//
// Performance notes (vs java.util.concurrent.ConcurrentHashMap):
// Java's CHM uses Unsafe.compareAndSwapObject on a raw Object[],
// giving it zero-indirection atomic access to slots. This impl
// uses Array<AtomicReference> (each slot is a heap object), adding
// ~16 bytes/slot and an extra pointer chase per probe. On JVM,
// Java's CHM will be 2-5x faster; this impl's value is
// cross-platform (JS, Native, WASM) where j.u.c doesn't exist.
// For JVM-only code, prefer java.util.concurrent.ConcurrentHashMap
// or wire an expect/actual that delegates to it.
// ─────────────────────────────────────────────────────────────────

class ConcurrentHashMap<K : Any, V : Any>(
    initialCapacity: Int = 64,
    private val loadFactor: Float = 0.70f
) {
    init {
        require(loadFactor > 0f && loadFactor < 1f) { "loadFactor must be in (0, 1), got $loadFactor" }
    }
    private sealed class Slot(val key: Any, val hash: Int) {
        fun holds(key: Any, hash: Int): Boolean = this.hash == hash && this.key == key
    }

    private class Entry(key: Any, val value: Any, hash: Int) : Slot(key, hash)

    private class Tomb(key: Any, hash: Int) : Slot(key, hash)

    private class Frozen(val entry: Entry) : Slot(entry.key, entry.hash)

    private class Moved(key: Any, hash: Int) : Slot(key, hash)

    private companion object {
        val REDIRECT = object { override fun toString() = "REDIRECT" }

        const val MIGRATION_CHUNK = 16

        fun nextPowerOf2(n: Int): Int {
            var v = max(n, 16)
            v--
            v = v or (v shr 1)
            v = v or (v shr 2)
            v = v or (v shr 4)
            v = v or (v shr 8)
            v = v or (v shr 16)
            return v + 1
        }

        // Multiplicative hash spread (Fibonacci hashing).
        // Distributes keys uniformly across power-of-2 table sizes.
        // Superior to XOR-shift for open addressing because it
        // breaks up sequential key patterns that cause clustering.
        fun spread(h: Int): Int {
            val x = h * 0x9E3779B9.toInt()
            return x xor (x ushr 16)
        }
    }

    private class Table(val capacity: Int, loadFactor: Float) {
        val mask: Int = capacity - 1
        val buckets: Array<AtomicReference<Any?>> = Array(capacity) { AtomicReference<Any?>(null) }
        val size = StripedCounter()
        val threshold: Int = (capacity * loadFactor).toInt()
        val remaining = AtomicInt(threshold)
        val nextTable: AtomicReference<Table?> = AtomicReference(null)
        val migrationIndex = AtomicInt(0)
        val migrated = AtomicBoolean(false)

        /** The first bucket of the next unclaimed migration chunk, or [capacity] once every chunk is claimed. */
        fun claimChunk(): Int =
            if (migrationIndex.load() < capacity) migrationIndex.fetchAndAdd(MIGRATION_CHUNK) else capacity

        /** True when bucket [i] already forwards its readers to the next table. */
        fun forwards(i: Int): Boolean = buckets[i].load().let { it === REDIRECT || it is Moved }

        /**
         * Runs [migrate] on every bucket that does not forward yet, since a chunk claimer may still be
         * mid-chunk. True when every bucket forwards afterwards, so the table can be marked migrated.
         */
        fun sweep(migrate: (Int) -> Unit): Boolean {
            var allForwarded = true
            for (i in 0 until capacity) {
                if (migrated.load()) break
                if (!forwards(i)) {
                    migrate(i)
                    if (!forwards(i)) allForwarded = false
                }
            }
            return allForwarded
        }

        /**
         * Puts [entry] here unless a slot for its key is already present. False when this table redirects or
         * has no free slot left, so the entry belongs to the table after it.
         */
        fun place(entry: Entry): Boolean {
            var idx = entry.hash and mask
            var probes = 0
            while (probes < capacity) {
                val bucket = buckets[idx]
                val slot = bucket.load()
                if (slot == null) {
                    if (!bucket.compareAndSet(null, entry)) continue
                    size.increment(entry.hash)
                    remaining.decrementAndFetch()
                    return true
                }
                if (slot === REDIRECT) return false
                if (slot is Slot && slot.holds(entry.key, entry.hash)) return true
                probes++
                idx = (idx + 1) and mask
            }
            return false
        }
    }

    private val table = AtomicReference(Table(nextPowerOf2(initialCapacity), loadFactor))

    val size: Int get() = currentTable().size.sum().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    internal val capacity: Int get() = currentTable().capacity

    @Suppress("UNCHECKED_CAST")
    operator fun get(key: K): V? {
        val hash = spread(key.hashCode())
        var t = currentTable()
        while (true) {
            var idx = hash and t.mask
            var probes = 0
            while (probes < t.capacity) {
                val slot = t.buckets[idx].load() ?: return null
                if (slot === REDIRECT) break
                slot as Slot
                if (slot.holds(key, hash)) {
                    when (slot) {
                        is Entry -> return slot.value as V
                        is Frozen -> return slot.entry.value as V
                        is Tomb -> return null
                        is Moved -> break
                    }
                }
                probes++
                idx = (idx + 1) and t.mask
            }
            t = t.nextTable.load() ?: return null
        }
    }

    fun put(key: K, value: V): V? = putInternal(key, value, onlyIfAbsent = false)

    fun putIfAbsent(key: K, value: V): V? = putInternal(key, value, onlyIfAbsent = true)

    @Suppress("UNCHECKED_CAST")
    fun remove(key: K): V? {
        val hash = spread(key.hashCode())
        while (true) {
            val t = currentTable()
            if (t.nextTable.load() != null) {
                helpMigrate(t)
                continue
            }
            var idx = hash and t.mask
            var probes = 0
            while (probes < t.capacity) {
                val bucket = t.buckets[idx]
                val slot = bucket.load() ?: return null
                if (slot === REDIRECT) break
                slot as Slot
                if (slot.holds(key, hash)) {
                    when (slot) {
                        is Entry -> {
                            if (!bucket.compareAndSet(slot, Tomb(key, hash))) continue
                            t.size.decrement(hash)
                            return slot.value as V
                        }
                        is Tomb -> return null
                        is Frozen, is Moved -> break
                    }
                }
                probes++
                idx = (idx + 1) and t.mask
            }
            if (probes == t.capacity) return null
            helpMigrate(t)
        }
    }

    fun containsKey(key: K): Boolean = get(key) != null

    operator fun set(key: K, value: V) { put(key, value) }

    fun getOrPut(key: K, defaultValue: () -> V): V {
        get(key)?.let { return it }
        val value = defaultValue()
        val existing = putIfAbsent(key, value)
        return existing ?: value
    }

    @Suppress("UNCHECKED_CAST")
    fun forEach(action: (K, V) -> Unit) {
        var t = currentTable()
        var start = 0
        val emitted = ArrayList<Any>()
        if (t.nextTable.load() == null) {
            while (start < t.capacity) {
                when (val slot = t.buckets[start].load()) {
                    is Entry -> {
                        emitted.add(slot.key)
                        action(slot.key as K, slot.value as V)
                    }

                    is Frozen -> {
                        emitted.add(slot.entry.key)
                        action(slot.entry.key as K, slot.entry.value as V)
                    }

                    REDIRECT, is Moved -> break
                }
                start++
            }
            if (start == t.capacity) return
        }
        val seen = HashSet<Any>(emitted.size * 2 + 16)
        for (i in 0 until emitted.size) seen.add(emitted[i])
        while (true) {
            for (i in start until t.capacity) {
                val entry = when (val slot = t.buckets[i].load()) {
                    is Entry -> slot
                    is Frozen -> slot.entry
                    else -> null
                }
                if (entry != null && seen.add(entry.key)) action(entry.key as K, entry.value as V)
            }
            t = t.nextTable.load() ?: return
            start = 0
        }
    }

    fun keys(): List<K> = buildList { forEach { k, _ -> add(k) } }
    fun values(): List<V> = buildList { forEach { _, v -> add(v) } }
    fun entries(): List<Pair<K, V>> = buildList { forEach { k, v -> add(k to v) } }

    @Suppress("UNCHECKED_CAST")
    private fun putInternal(key: K, value: V, onlyIfAbsent: Boolean): V? {
        val hash = spread(key.hashCode())
        val entry = Entry(key, value, hash)
        while (true) {
            val t = currentTable()
            if (t.nextTable.load() != null) {
                helpMigrate(t)
                continue
            }
            var idx = hash and t.mask
            var probes = 0
            while (probes < t.capacity) {
                val bucket = t.buckets[idx]
                val slot = bucket.load()
                if (slot == null) {
                    if (!bucket.compareAndSet(null, entry)) continue
                    t.size.increment(hash)
                    if (t.remaining.decrementAndFetch() <= 0) triggerResize(t)
                    return null
                }
                if (slot === REDIRECT) break
                slot as Slot
                if (slot.holds(key, hash)) {
                    when (slot) {
                        is Entry -> {
                            if (onlyIfAbsent) return slot.value as V
                            if (!bucket.compareAndSet(slot, entry)) continue
                            return slot.value as V
                        }
                        is Tomb -> {
                            if (!bucket.compareAndSet(slot, entry)) continue
                            t.size.increment(hash)
                            return null
                        }
                        is Frozen, is Moved -> break
                    }
                }
                probes++
                idx = (idx + 1) and t.mask
            }
            if (probes == t.capacity) triggerResize(t) else helpMigrate(t)
        }
    }

    private fun triggerResize(t: Table) {
        if (t.nextTable.load() == null) {
            val grow = t.size.sum() * 2 >= t.threshold
            t.nextTable.compareAndSet(null, Table(if (grow) t.capacity * 2 else t.capacity, loadFactor))
        }
        helpMigrate(t)
    }

    private fun helpMigrate(t: Table) {
        val next = t.nextTable.load() ?: return
        while (!t.migrated.load()) {
            val start = t.claimChunk()
            if (start < t.capacity) {
                for (i in start until minOf(start + MIGRATION_CHUNK, t.capacity)) migrateBucket(t, next, i)
            } else if (t.sweep { migrateBucket(t, next, it) }) {
                t.migrated.store(true)
            }
        }
        table.compareAndSet(t, next)
    }

    private fun migrateBucket(t: Table, next: Table, i: Int) {
        val bucket = t.buckets[i]
        while (true) {
            when (val slot = bucket.load()) {
                null -> if (bucket.compareAndSet(null, REDIRECT)) return
                REDIRECT, is Moved -> return
                is Tomb -> if (bucket.compareAndSet(slot, Moved(slot.key, slot.hash))) return
                is Entry -> bucket.compareAndSet(slot, Frozen(slot))
                is Frozen -> {
                    transfer(next, slot.entry)
                    bucket.compareAndSet(slot, Moved(slot.key, slot.hash))
                    return
                }
            }
        }
    }

    private fun transfer(initialTarget: Table, entry: Entry) {
        var t = initialTarget
        while (!t.place(entry)) {
            if (t.nextTable.load() == null) {
                t.nextTable.compareAndSet(null, Table(t.capacity * 2, loadFactor))
            }
            t = t.nextTable.load()!!
        }
    }

    private fun currentTable(): Table {
        var t = table.load()
        while (true) {
            val next = t.nextTable.load()
            if (next == null || !t.migrated.load()) return t
            table.compareAndSet(t, next)
            t = next
        }
    }

    fun clear() {
        forEach { key, _ -> remove(key) }
    }

    override fun toString(): String {
        val sb = StringBuilder("{")
        var first = true
        forEach { k, v ->
            if (!first) sb.append(", ")
            sb.append("$k=$v")
            first = false
        }
        sb.append("}")
        return sb.toString()
    }
}
