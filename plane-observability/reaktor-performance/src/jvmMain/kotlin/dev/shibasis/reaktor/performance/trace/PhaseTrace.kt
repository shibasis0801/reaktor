package dev.shibasis.reaktor.performance.trace

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receives marks as they happen and the final record of each request, on the thread that made them.
 * That thread can be an input or render thread: hand anything slower than a queue offer to another
 * thread. A failing observer is counted by its ledger and never reaches the code being traced.
 */
interface TraceObserver {
    fun marked(trace: PhaseTrace, mark: PhaseMark) = Unit

    fun finished(snapshot: TraceSnapshot) = Unit
}

/**
 * The phases of one request against one monotonic origin. Any thread may mark it. It keeps at most
 * [capacity] marks and never a payload: callers describe work with counts and sizes.
 */
class PhaseTrace internal constructor(
    val request: String,
    val scenario: String,
    val origin: TraceOrigin,
    expected: List<String>,
    private val capacity: Int,
    private val monotonicNanos: () -> Long,
    private val observer: TraceObserver,
) {
    private val lock = Any()
    private val expected = LinkedHashSet(expected)
    private val marks = ArrayList<PhaseMark>()
    private val attributes = LinkedHashMap<String, String>()
    private var dropped = 0
    private var late = 0
    private var terminal: TraceSnapshot? = null

    val isOpen: Boolean get() = synchronized(lock) { terminal == null }

    /** Marks that arrived after the request ended. They are counted here and never change its record. */
    val lateMarks: Int get() = synchronized(lock) { late }

    /** An instant, read from the monotonic clock now. */
    fun mark(name: String, attributes: Map<String, String> = emptyMap()) =
        record(PhaseMark(name, sinceOrigin(monotonicNanos()), thread = threadName(), attributes = attributes.toMap()))

    /** A time that was not read here and now, such as a process clock, given as an offset from the origin. */
    fun infer(name: String, offsetNanos: Long, attributes: Map<String, String> = emptyMap()) =
        record(PhaseMark(name, offsetNanos, evidence = PhaseEvidence.Inferred, attributes = attributes.toMap()))

    /** A time another clock places [nanosAgo] before now, such as the timestamp an input event carries. */
    fun inferAgo(name: String, nanosAgo: Long) = infer(name, sinceOrigin(monotonicNanos()) - nanosAgo)

    /** Times [block]. A block that throws or is cancelled is still recorded, marked `ended=abnormally`. */
    inline fun <T> span(name: String, block: () -> T): T {
        val started = spanStarted()
        var completed = false
        try {
            return block().also { completed = true }
        } finally {
            spanEnded(name, started, completed)
        }
    }

    /** Starts a span that other code ends, such as the wait between queueing work and running it. */
    fun begin(name: String): PendingSpan = PendingSpan(this, name, monotonicNanos())

    /** A fact about the whole request: a kind, a count, a size. Never content. */
    fun describe(key: String, value: String) {
        synchronized(lock) { if (terminal == null) attributes[key] = value }
    }

    /** Declares further phases this request has to reach, once the path it takes is known. */
    fun expect(names: List<String>) {
        synchronized(lock) { if (terminal == null) expected += names }
    }

    /** Ends the request once. Every later call, and every later [snapshot], returns that same record. */
    fun finish(outcome: TraceOutcome = TraceOutcome.Completed): TraceSnapshot {
        var first = false
        val record = synchronized(lock) {
            terminal ?: capture(outcome).also {
                terminal = it
                first = true
            }
        }
        if (first) observer.finished(record)
        return record
    }

    /** The record so far while the request is open, and its frozen final record afterwards. */
    fun snapshot(): TraceSnapshot = synchronized(lock) { terminal ?: capture(outcome = null) }

    @PublishedApi
    internal fun spanStarted(): Long = monotonicNanos()

    @PublishedApi
    internal fun spanEnded(name: String, startedNanos: Long, completed: Boolean) = record(
        PhaseMark(
            name = name,
            offsetNanos = sinceOrigin(startedNanos),
            durationNanos = monotonicNanos() - startedNanos,
            thread = threadName(),
            attributes = if (completed) emptyMap() else mapOf("ended" to "abnormally"),
        ),
    )

    private fun record(mark: PhaseMark) {
        if (keep(mark)) observer.marked(this, mark)
    }

    private fun keep(mark: PhaseMark): Boolean = synchronized(lock) {
        when {
            terminal != null -> late++
            marks.size >= capacity -> dropped++
            else -> return@synchronized marks.add(mark)
        }
        false
    }

    private fun capture(outcome: TraceOutcome?): TraceSnapshot {
        val seen = marks.mapTo(HashSet()) { it.name }
        return TraceSnapshot(
            request = request,
            scenario = scenario,
            origin = origin,
            marks = marks.sortedBy { it.offsetNanos },
            missing = expected.filterNot { it in seen },
            dropped = dropped,
            outcome = outcome,
            attributes = attributes.toMap(),
        )
    }

    private fun sinceOrigin(nanos: Long): Long = nanos - origin.monotonicNanos

    private fun threadName(): String = Thread.currentThread().name
}

/** A span that has started and is ended, once, by whoever sees its end. An unended one records nothing. */
class PendingSpan internal constructor(
    private val trace: PhaseTrace,
    private val name: String,
    private val startedNanos: Long,
) {
    private val ended = AtomicBoolean()

    fun end() {
        if (ended.compareAndSet(false, true)) trace.spanEnded(name, startedNanos, completed = true)
    }
}
