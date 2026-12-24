package dev.shibasis.reaktor.performance.trace

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How a time in a trace was obtained. */
@Serializable
enum class PhaseEvidence {
    /** Read from the monotonic clock at the place the phase happened. */
    Sampled,

    /** Derived later from another clock or record, so it carries that source's error. */
    Inferred,
}

/** How a request ended. A trace that is still open has no outcome. */
@Serializable
enum class TraceOutcome { Completed, Failed, Superseded, Abandoned }

/**
 * The instant every offset of one trace counts from. The wall and process clocks are read at that
 * same instant, so the records of two processes can be lined up and a cold start told from a warm
 * one. Durations only ever come from [monotonicNanos].
 */
@Serializable
data class TraceOrigin(
    val monotonicNanos: Long,
    val epochMillis: Long,
    val processUptimeMillis: Long,
)

/** One phase of a request: an instant when [durationNanos] is null, otherwise a span starting at [offsetNanos]. */
@Serializable
data class PhaseMark(
    val name: String,
    val offsetNanos: Long,
    val durationNanos: Long? = null,
    val evidence: PhaseEvidence = PhaseEvidence.Sampled,
    val thread: String = "",
    val attributes: Map<String, String> = emptyMap(),
) {
    val endNanos: Long get() = offsetNanos + (durationNanos ?: 0L)
}

/**
 * Everything one request recorded. [missing] lists the declared phases that never happened, which is
 * not the same as a phase that took no time. [dropped] counts marks that arrived past the capacity
 * or after the request ended.
 */
@Serializable
data class TraceSnapshot(
    val request: String,
    val scenario: String,
    val origin: TraceOrigin,
    val marks: List<PhaseMark> = emptyList(),
    val missing: List<String> = emptyList(),
    val dropped: Int = 0,
    val outcome: TraceOutcome? = null,
    val attributes: Map<String, String> = emptyMap(),
) {
    fun mark(name: String): PhaseMark? = marks.firstOrNull { it.name == name }

    /** Nanoseconds from the start of [from] to the start of [to]; null when either never happened. */
    fun between(from: String, to: String): Long? {
        val start = mark(from) ?: return null
        val end = mark(to) ?: return null
        return end.offsetNanos - start.offsetNanos
    }

    /** One line of JSON, the form every sink and collector exchanges. */
    fun toLine(): String = wire.encodeToString(serializer(), this)

    companion object {
        private val wire = Json {
            encodeDefaults = false
            ignoreUnknownKeys = true
        }

        fun parse(line: String): TraceSnapshot? =
            runCatching { wire.decodeFromString(serializer(), line.trim()) }.getOrNull()
    }
}
