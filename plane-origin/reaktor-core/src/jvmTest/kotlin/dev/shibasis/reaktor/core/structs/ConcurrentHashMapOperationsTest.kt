package dev.shibasis.reaktor.core.structs

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConcurrentHashMapOperationsTest {
    @Test
    fun forEachSupportsInPlaceRemovalAndConsistentView() {
        val map = ConcurrentHashMap<String, Int>(initialCapacity = 16)
        repeat(100) { map.put("k-$it", it) }

        val removed = mutableListOf<String>()
        map.forEach { key, value ->
            if (value % 2 == 0) {
                map.remove(key)
                removed += key
            }
        }

        assertEquals(50, removed.size)
        assertEquals(50, map.size)
        for (i in 0 until 100) {
            if (i % 2 == 0) {
                assertFalse(map.containsKey("k-$i"))
            } else {
                assertEquals(i, map["k-$i"])
            }
        }
    }

    @Test
    fun concurrentIterationAndMutationsStaySafeAcrossResizes() {
        val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
        val writers = 4
        val readers = 4
        val keysPerWriter = 1_500
        val pool = Executors.newFixedThreadPool(writers + readers)
        val start = CountDownLatch(1)
        val doneWriters = CountDownLatch(writers)
        val doneReaders = CountDownLatch(readers)
        val failures = AtomicInteger(0)

        try {
            repeat(writers) { writer ->
                pool.submit {
                    try {
                        start.await()
                        val base = writer * keysPerWriter
                        for (i in base until base + keysPerWriter) {
                            map.put(i, i * 3)
                            if (i % 5 == 0) map.remove(i)
                        }
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        doneWriters.countDown()
                    }
                }
            }
            repeat(readers) {
                pool.submit {
                    try {
                        start.await()
                        while (doneWriters.count > 0) {
                            val seen = HashSet<Int>()
                            map.forEach { k, v ->
                                check(v == k * 3) { "Unexpected value $v for key $k" }
                                check(seen.add(k)) { "Duplicate key $k during concurrent iteration" }
                            }
                        }
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        doneReaders.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(doneWriters.await(30, TimeUnit.SECONDS))
            assertTrue(doneReaders.await(30, TimeUnit.SECONDS))
            assertEquals(0, failures.get())

            val expectedCount = writers * keysPerWriter * 4 / 5
            assertEquals(expectedCount, map.size)
            assertEquals(expectedCount, map.keys().size)
            assertEquals(expectedCount, map.values().size)
            assertEquals(expectedCount, map.entries().size)
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    private class Key(val id: Int, private val hash: Int) {
        override fun hashCode() = hash
        override fun equals(other: Any?) = other is Key && other.id == id
        override fun toString() = "Key($id)"
    }

    private fun assertExactly(map: ConcurrentHashMap<Int, Int>, universe: Int, expected: (Int) -> Int?) {
        val wanted = (0 until universe).mapNotNull { k -> expected(k)?.let { k to it } }.toMap()
        val entries = map.entries()
        assertEquals(wanted.size, entries.size)
        assertEquals(wanted, entries.toMap())
        assertEquals(wanted.size, map.keys().size)
        assertEquals(wanted.size, map.values().size)
        assertEquals(wanted.size, map.size)
        for (k in 0 until universe) assertEquals(expected(k), map[k], "key $k")
    }

    private fun runTogether(threads: Int, body: (Int) -> Unit) {
        val pool = Executors.newFixedThreadPool(threads)
        val start = CyclicBarrier(threads)
        try {
            val tasks = (0 until threads).map { t ->
                pool.submit {
                    start.await()
                    body(t)
                }
            }
            tasks.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun sequentialPutAndRemoveKeepSizeAndContentsExact() {
        val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
        for (i in 0 until 6_000) {
            map.put(i, i * 3)
            if (i % 5 == 0) map.remove(i)
        }
        assertExactly(map, 6_000) { if (it % 5 == 0) null else it * 3 }
    }

    @Test
    fun aKeyBehindARemovedKeyStaysInOneSlot() {
        val map = ConcurrentHashMap<Key, String>(initialCapacity = 16)
        val first = Key(1, 7)
        val second = Key(2, 7)
        map.put(first, "a")
        map.put(second, "v1")
        assertEquals("a", map.remove(first))
        assertEquals("v1", map.putIfAbsent(second, "x"))
        assertEquals("v1", map.put(second, "v2"))
        assertEquals(listOf(second), map.keys())
        assertEquals(1, map.size)
        assertEquals("v2", map.remove(second))
        assertNull(map[second])
        assertNull(map[first])
        assertEquals(0, map.size)
        assertEquals(emptyList(), map.keys())
        assertNull(map.put(first, "b"))
        assertEquals(listOf(first), map.keys())
        assertEquals(1, map.size)
    }

    @Test
    fun equalHashKeysKeepTheTableSmall() {
        val map = ConcurrentHashMap<Key, Int>(initialCapacity = 16)
        repeat(40) { map.put(Key(it, 0), it) }
        repeat(40) { assertEquals(it, map[Key(it, 0)]) }
        assertEquals(40, map.size)
        assertEquals(40, map.keys().toSet().size)
        assertTrue(map.capacity <= 128, "capacity ${map.capacity}")
    }

    @Test
    fun churnThroughManyKeysKeepsTheTableBounded() {
        val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
        repeat(50) { map.put(it, it) }
        for (k in 50 until 200_050) {
            map.put(k, k)
            map.remove(k - 50)
        }
        assertTrue(map.capacity <= 512, "capacity ${map.capacity}")
        assertExactly(map, 200_050) { if (it >= 200_000) it else null }
    }

    @Test
    fun concurrentPutAndRemoveKeepExactContentsAcrossRounds() {
        repeat(10) {
            val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
            runTogether(4) { writer ->
                val base = writer * 1_500
                for (i in base until base + 1_500) {
                    map.put(i, i * 3)
                    if (i % 5 == 0) map.remove(i)
                }
            }
            assertExactly(map, 6_000) { if (it % 5 == 0) null else it * 3 }
        }
    }

    @Test
    fun ownersReadTheirOwnWritesAcrossResizes() {
        val threads = 8
        repeat(10) {
            val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
            val misses = AtomicInteger(0)
            runTogether(threads) { t ->
                for (j in 0 until 1_500) {
                    val k = t + threads * j
                    map.put(k, k + 1)
                    if (map[k] != k + 1) misses.incrementAndGet()
                    map.put(k, k + 2)
                    if (map[k] != k + 2) misses.incrementAndGet()
                    map.remove(k)
                    if (map[k] != null) misses.incrementAndGet()
                    map.put(k, k + 3)
                    if (map[k] != k + 3) misses.incrementAndGet()
                    if (k % 4 == 0) map.remove(k)
                }
            }
            assertEquals(0, misses.get())
            assertExactly(map, threads * 1_500) { if (it % 4 == 0) null else it + 3 }
        }
    }

    @Test
    fun sharedKeysSettleToExactContentsAfterChurn() {
        val threads = 8
        val keys = 3_000
        repeat(10) { round ->
            val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
            val settle = CyclicBarrier(threads)
            runTogether(threads) { t ->
                val random = Random(round * 31 + t)
                repeat(6_000) {
                    val k = random.nextInt(keys)
                    if (random.nextInt(3) == 0) map.remove(k) else map.put(k, -1 - random.nextInt(1_000))
                }
                settle.await()
                val order = if (t % 2 == 0) 0 until keys else keys - 1 downTo 0
                for (k in order) if (k % 3 == 0) map.remove(k) else map.put(k, k * 7)
            }
            assertExactly(map, keys) { if (it % 3 == 0) null else it * 7 }
        }
    }

    @Test
    fun iterationVisitsEveryStableKeyWhileResizing() {
        val stable = 200
        val churn = 20_000
        repeat(10) {
            val map = ConcurrentHashMap<Int, Int>(initialCapacity = 16)
            for (k in 0 until stable) map.put(k, k * 5)
            val writing = AtomicInteger(4)
            val faults = AtomicInteger(0)
            runTogether(8) { t ->
                if (t < 4) {
                    val base = stable + t * churn
                    for (k in base until base + churn) {
                        map.put(k, k * 5)
                        if (k % 8 != 0) map.remove(k)
                    }
                    writing.decrementAndGet()
                } else {
                    while (writing.get() > 0) {
                        val seen = HashSet<Int>()
                        map.forEach { k, v -> if (!seen.add(k) || v != k * 5) faults.incrementAndGet() }
                        if (!(0 until stable).all { it in seen }) faults.incrementAndGet()
                    }
                }
            }
            assertEquals(0, faults.get())
            assertExactly(map, stable + 4 * churn) { if (it < stable || it % 8 == 0) it * 5 else null }
        }
    }

    @Test
    fun writersFinishWhileAMigrationCopyIsPaused() {
        val pause = AtomicBoolean(false)
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        class Slow(val id: Int) {
            override fun hashCode() = 0
            override fun equals(other: Any?): Boolean {
                if (other !is Slow) return false
                if (id == 0 && other.id == 1 && pause.compareAndSet(true, false)) {
                    paused.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return id == other.id
            }
        }

        val map = ConcurrentHashMap<Slow, Int>(initialCapacity = 16)
        repeat(10) { map.put(Slow(it), it) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            pause.set(true)
            val resizing = pool.submit { map.put(Slow(10), 10) }
            assertTrue(paused.await(10, TimeUnit.SECONDS))
            pool.submit {
                map.put(Slow(11), 11)
                map.put(Slow(3), 33)
                map.remove(Slow(5))
                map.remove(Slow(1))
            }.get(10, TimeUnit.SECONDS)
            val expected = mapOf(0 to 0, 2 to 2, 3 to 33, 4 to 4, 6 to 6, 7 to 7, 8 to 8, 9 to 9, 10 to 10, 11 to 11)
            fun check() {
                for (id in 0..11) assertEquals(expected[id], map[Slow(id)], "key $id")
                assertEquals(expected.size, map.size)
                assertEquals(expected.keys, map.keys().map { it.id }.toSet())
                assertEquals(expected.size, map.keys().size)
            }
            check()
            release.countDown()
            resizing.get(10, TimeUnit.SECONDS)
            check()
        } finally {
            release.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }
}
