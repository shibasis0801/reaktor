package dev.shibasis.reaktor.core.time

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ClockTest {
    @Test
    fun systemClockReadsForward() {
        val first = SystemClock.nowMillis()
        val second = SystemClock.nowMillis()
        assertTrue(first > 0L, "the platform clock reads an epoch")
        assertTrue(second >= first, "the platform clock does not run backwards")
    }

    @Test
    fun testClockMovesOnlyWhenMoved() {
        val clock = TestClock(start = 1_000L)
        assertEquals(1_000L, clock.nowMillis())
        assertEquals(1_000L, clock.nowMillis())

        clock.advance(30.seconds)
        assertEquals(31_000L, clock.nowMillis())

        clock.advance(2.minutes)
        assertEquals(151_000L, clock.nowMillis())

        clock.set(7L)
        assertEquals(7L, clock.nowMillis())
    }

    @Test
    fun testClockSubstitutesForTheCapability() {
        val clock = TestClock()
        val reader: Clock = clock
        clock.advance(5.seconds)
        assertEquals(5_000L, reader.nowMillis())
    }
}
