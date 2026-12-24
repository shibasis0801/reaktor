package dev.shibasis.reaktor.core.time

import dev.shibasis.reaktor.core.structs.TtlLruCache
import dev.shibasis.reaktor.core.utils.epochTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

class ClockOwnershipTest {
    @Test
    fun logicalEventsAndExpiryShareTheOwnersClock() {
        val clock = TestClock(1_000)
        val cache = TtlLruCache<String, Int>(2, 5.milliseconds, clock)
        cache.put("a", 1)
        cache.put("b", 2)
        val start = ClockReading.Zero.next(clock)
        assertEquals(ClockReading(epochTime(clock), 0), start)

        clock.advance(4.milliseconds)
        assertEquals(1, cache.get("a"))
        assertNull(start.observe(ClockReading(1_006, 0), clock, maxDriftMillis = 1))
        clock.advance(1.milliseconds)
        assertEquals(ClockReading(1_006, 1), start.observe(ClockReading(1_006, 0), clock, maxDriftMillis = 1))
        assertNull(cache.remove("b"))
        assertEquals(0, cache.size)
    }

    @Test
    fun deadlinesDoNotWrapAndClockInstancesAreIsolated() {
        val clock = TestClock(Long.MAX_VALUE - 2)
        val cache = TtlLruCache<String, Int>(1, 5.milliseconds, clock)
        cache.put("item", 7)
        val other = TestClock(10)
        other.advance(100.milliseconds)
        assertEquals(7, cache.get("item"))
        clock.advance(2.milliseconds)
        assertNull(cache.get("item"))
        assertEquals(110L, epochTime(other))
    }
}
