package dev.shibasis.reaktor.core.time

import dev.shibasis.reaktor.core.time.ClockReading.Companion.MAX_COUNTER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClockReadingTest {
    @Test
    fun aLaterWallClockStartsANewMillisecond() = assertEquals(ClockReading(20, 0), ClockReading(10, 5).next(20))

    @Test
    fun aStalledOrBackwardWallClockCountsWithinTheMillisecond() {
        assertEquals(ClockReading(10, 6), ClockReading(10, 5).next(10))
        assertEquals(ClockReading(10, 6), ClockReading(10, 5).next(3))
    }

    @Test
    fun aFullCounterBorrowsTheNextMillisecond() =
        assertEquals(ClockReading(11, 0), ClockReading(10, MAX_COUNTER).next(10))

    @Test
    fun theLastMillisecondCannotCarry() {
        assertFailsWith<IllegalArgumentException> { ClockReading(Long.MAX_VALUE, MAX_COUNTER).next(0) }
    }

    @Test
    fun aWallClockBeforeTheEpochReadsAsTheEpoch() = assertEquals(ClockReading(0, 1), ClockReading.Zero.next(-5))

    @Test
    fun observingARemoteReadingOrdersAfterBoth() {
        val local = ClockReading(100, 3)
        val remote = ClockReading(100, 7)
        val merged = assertNotNull(local.observe(remote, nowMillis = 90, maxDriftMillis = 1_000))
        assertEquals(ClockReading(100, 8), merged)
        assertTrue(merged > local && merged > remote)
    }

    @Test
    fun aRemoteReadingPastTheDriftBoundIsRefused() =
        assertNull(ClockReading.Zero.observe(ClockReading(5_000, 0), nowMillis = 1_000, maxDriftMillis = 3_999))

    @Test
    fun aRemoteReadingAtTheDriftBoundIsAccepted() =
        assertEquals(ClockReading(5_000, 1), ClockReading.Zero.observe(ClockReading(5_000, 0), 1_000, 4_000))

    @Test
    fun aWallClockAheadOfBothReadingsResetsTheCounter() =
        assertEquals(ClockReading(50, 0), ClockReading(10, 4).observe(ClockReading(20, 9), 50, 0))

    @Test
    fun aNegativeDriftBoundIsRefused() {
        assertFailsWith<IllegalArgumentException> { ClockReading.Zero.observe(ClockReading.Zero, 0, -1) }
    }

    @Test
    fun readingsOrderByWallClockThenCounter() {
        val readings = listOf(ClockReading(2, 0), ClockReading(1, 9), ClockReading(2, 1))
        assertEquals(listOf(ClockReading(1, 9), ClockReading(2, 0), ClockReading(2, 1)), readings.sorted())
    }

    @Test
    fun readingsOutsideTheClockAreRefused() {
        assertFailsWith<IllegalArgumentException> { ClockReading(-1, 0) }
        assertFailsWith<IllegalArgumentException> { ClockReading(0, -1) }
        assertFailsWith<IllegalArgumentException> { ClockReading(0, MAX_COUNTER + 1) }
    }
}
