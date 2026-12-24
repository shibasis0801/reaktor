package dev.shibasis.reaktor.performance.trace

import java.lang.management.ManagementFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** The three clocks a trace origin reads together. Tests pass their own to make time explicit. */
class TraceClocks(
    val monotonicNanos: () -> Long,
    val epochMillis: () -> Long,
    val processUptimeMillis: () -> Long,
) {
    fun origin(): TraceOrigin = TraceOrigin(monotonicNanos(), epochMillis(), processUptimeMillis())

    companion object {
        val Jvm = TraceClocks(
            monotonicNanos = System::nanoTime,
            epochMillis = System::currentTimeMillis,
            processUptimeMillis = { ManagementFactory.getRuntimeMXBean().uptime },
        )
    }
}

/**
 * Opens request traces and keeps the latest [retained] of them, open or finished, for collection.
 * Request ids carry the ledger's [process] tag and a sequence number, so they stay unique and
 * ordered when several processes write one log.
 */
class TraceLedger(
    private val retained: Int = 32,
    private val marksPerTrace: Int = 128,
    observer: TraceObserver = object : TraceObserver {},
    private val clocks: TraceClocks = TraceClocks.Jvm,
) {
    init {
        require(retained > 0 && marksPerTrace > 0) { "A ledger keeps at least one trace and one mark" }
    }

    val process: String = UUID.randomUUID().toString().take(8)
    private val sequence = AtomicLong()
    private val traces = ArrayDeque<PhaseTrace>()
    private val guarded = GuardedObserver(observer)

    /** Observer calls that threw. The traced code never sees them, so this is where they show. */
    val observerFailures: Long get() = guarded.failures.get()

    /** [expected] declares the phases a finished request should have, so absent ones are reported. */
    fun open(
        scenario: String,
        expected: List<String> = emptyList(),
        origin: TraceOrigin = clocks.origin(),
    ): PhaseTrace {
        val trace = PhaseTrace(
            request = "$process-${sequence.incrementAndGet()}",
            scenario = scenario,
            origin = origin,
            expected = expected.toList(),
            capacity = marksPerTrace,
            monotonicNanos = clocks.monotonicNanos,
            observer = guarded,
        )
        synchronized(traces) {
            traces.addLast(trace)
            while (traces.size > retained) traces.removeFirst()
        }
        return trace
    }

    /** Oldest first. Open requests appear with a null outcome and the phases recorded so far. */
    fun recent(): List<TraceSnapshot> = synchronized(traces) { traces.toList() }.map(PhaseTrace::snapshot)
}

private class GuardedObserver(private val observer: TraceObserver) : TraceObserver {
    val failures = AtomicLong()

    override fun marked(trace: PhaseTrace, mark: PhaseMark) {
        runCatching { observer.marked(trace, mark) }.onFailure { failures.incrementAndGet() }
    }

    override fun finished(snapshot: TraceSnapshot) {
        runCatching { observer.finished(snapshot) }.onFailure { failures.incrementAndGet() }
    }
}
