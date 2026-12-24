package dev.shibasis.reaktor.core.time

import kotlinx.atomicfu.atomic
import kotlin.time.Duration
import kotlin.time.Clock as KotlinClock

/**
 * The one reading of wall-clock time a subsystem is allowed to take.
 *
 * Deadlines, idempotency caches, restart windows and timed state machines all need to agree on
 * "now", and a test needs to move it without sleeping. Taking it from a capability rather than
 * from the platform is what makes those subsystems deterministic.
 */
fun interface Clock {
    fun nowMillis(): Long
}

/** Default wall time. Owners may inject a replay or test clock without changing process state. */
object SystemClock : Clock {
    override fun nowMillis(): Long = KotlinClock.System.now().toEpochMilliseconds()
}

/** Clock whose reading moves only when a test moves it, so expiry is asserted and never slept on. */
class TestClock(start: Long = 0L) : Clock {
    private val millis = atomic(start)

    override fun nowMillis(): Long = millis.value

    fun advance(by: Duration): Long = millis.addAndGet(by.inWholeMilliseconds)

    fun set(epochMillis: Long) {
        millis.value = epochMillis
    }
}
