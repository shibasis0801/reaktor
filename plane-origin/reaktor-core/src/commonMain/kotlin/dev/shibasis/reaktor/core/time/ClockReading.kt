package dev.shibasis.reaktor.core.time

import dev.shibasis.reaktor.core.backend.CoreKernel

/**
 * A hybrid logical clock reading: the wall-clock millisecond an event was stamped at and a [counter] that
 * orders the events stamped within that millisecond. Readings order by [wallMillis], then [counter], so
 * causally later events always carry greater readings even when wall clocks disagree.
 */
data class ClockReading(val wallMillis: Long, val counter: Int) : Comparable<ClockReading> {
    init {
        require(wallMillis >= 0) { "A clock reading starts at the epoch, got $wallMillis" }
        require(counter in 0..MAX_COUNTER) { "A clock counter runs from 0 to $MAX_COUNTER, got $counter" }
    }

    override fun compareTo(other: ClockReading): Int = CoreKernel.select().compare(this, other)

    /** Sample the owner's clock once per event, also when the wall clock moves backwards. */
    fun next(clock: Clock): ClockReading = next(clock.nowMillis())

    fun observe(remote: ClockReading, clock: Clock, maxDriftMillis: Long): ClockReading? =
        observe(remote, clock.nowMillis(), maxDriftMillis)

    /** The reading of a local event at [nowMillis]: later than this one even when the wall clock went back. */
    fun next(nowMillis: Long): ClockReading = CoreKernel.select().next(this, nowMillis)

    /**
     * The reading after [remote] arrives at [nowMillis], later than this one and [remote], or null when
     * [remote] runs more than [maxDriftMillis] ahead of the local wall clock and is refused.
     */
    fun observe(remote: ClockReading, nowMillis: Long, maxDriftMillis: Long): ClockReading? =
        CoreKernel.select().observe(this, remote, nowMillis, maxDriftMillis)

    companion object {
        /** The greatest counter; one more event in the same millisecond borrows the next millisecond. */
        const val MAX_COUNTER: Int = 999_999

        val Zero: ClockReading = ClockReading(0, 0)
    }
}
