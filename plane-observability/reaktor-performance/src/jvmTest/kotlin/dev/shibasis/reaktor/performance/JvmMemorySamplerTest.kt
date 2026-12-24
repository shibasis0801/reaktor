package dev.shibasis.reaktor.performance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JvmMemorySamplerTest {
    @Test
    fun samplesHeapOffHeapMappedAndObservedGcPauses() {
        JvmMemorySampler(maxPauseSamples = 16).start().use { sampler ->
            sampler.recordObservedPause(0.4)
            sampler.recordObservedPause(1.2)
            sampler.recordObservedPause(4.8)

            val first = sampler.sample(structLiveBytes = 750_000, structCapacityBytes = 1_000_000)
            assertTrue((first.usedBytes ?: 0L) > 0L)
            assertTrue((first.totalBytes ?: 0L) >= (first.usedBytes ?: 0L))
            assertTrue((first.offHeapUsedBytes ?: -1L) >= 0L)
            assertTrue((first.mappedBytes ?: -1L) >= 0L)
            assertNotNull(first.gcPauseCount)
            assertNotNull(first.gcPauseTotalMs)
            assertEquals(4.8, first.gcPauseMaxMs)
            assertEquals(0.25, first.structWasteRatio)

            // Allocate briefly so consecutive sample computes a non-negative allocation rate.
            val scratch = ByteArray(128 * 1024) { it.toByte() }
            assertEquals(128 * 1024, scratch.size)
            val second = sampler.sample()
            second.allocationRateBytesPerSec?.let { rate ->
                assertTrue(rate >= 0.0)
            }
        }
    }
}
