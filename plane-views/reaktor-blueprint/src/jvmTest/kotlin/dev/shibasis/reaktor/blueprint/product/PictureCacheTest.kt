package dev.shibasis.reaktor.blueprint.product

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PictureCacheTest {
    @Test
    fun lruEvictsOldestUntouchedEntriesToStayWithinByteBudget() {
        val cache = PictureCache(maxBytes = 1_000L)
        val evicted = ArrayList<Int>()

        cache.put(key = 0, bytes = 400L, frame = 1L) { evicted += it }
        cache.put(key = 1, bytes = 400L, frame = 1L) { evicted += it }
        cache.touch(key = 0, frame = 2L)
        cache.put(key = 2, bytes = 400L, frame = 3L) { evicted += it }

        assertEquals(listOf(1), evicted)
        assertEquals(800L, cache.totalBytes)
        assertEquals(2, cache.size)
    }

    @Test
    fun remapPreservesKeptCardsAndDropsRemovedOnes() {
        val cache = PictureCache(maxBytes = 4_000L)
        cache.put(key = 0, bytes = 500L, frame = 1L) {}
        cache.put(key = 2, bytes = 700L, frame = 1L) {}
        cache.put(key = 4, bytes = 900L, frame = 1L) {}

        cache.remap(intArrayOf(2, -1))
        assertEquals(900L, cache.totalBytes)
        assertEquals(1, cache.size)
        assertTrue(cache.totalBytes <= cache.maxBytes)
    }

    @Test
    fun visibleDemandConvergesEvenAtFourTimesTheByteBudget() {
        for (count in listOf(2, 4, 5, 8, 16)) {
            val cache = PictureCache(100)
            val resident = mutableSetOf<Int>()
            for (frame in 1L..150L) {
                resident.forEach { cache.touch(it, frame) }
                repeat(count) { key ->
                    if (key !in resident && cache.put(key, 25, frame) { error("Evicted visible entry $it") }) {
                        resident += key
                    }
                }
                assertEquals(minOf(count, 4).toLong(), cache.admissions)
                assertTrue(cache.totalBytes <= cache.maxBytes)
                assertEquals(0.0, cache.evictionRate)
            }
        }
    }

    @Test
    fun rejectOversizeAndProtectOldFaceDuringReplacement() {
        val cache = PictureCache(100)
        val victims = mutableListOf<Int>()
        cache.put(0, 60, 1) { victims += it }
        cache.put(2, 40, 1) { victims += it }
        cache.touch(2, 2)
        assertTrue(!cache.put(4, 101, 2) { victims += it })
        assertTrue(!cache.put(2, 101, 2) { victims += it })
        assertEquals(100L, cache.totalBytes)
        assertTrue(cache.put(4, 55, 2) { victims += it })
        assertTrue(!cache.put(2, 50, 2) { victims += it })
        assertEquals(95L, cache.totalBytes)
        assertEquals(listOf(0), victims)
        assertEquals(0L, cache.visibleEvictions)
        assertEquals(3L, cache.rejections)
    }
}
