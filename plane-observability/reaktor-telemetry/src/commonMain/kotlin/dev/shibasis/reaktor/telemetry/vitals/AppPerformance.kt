package dev.shibasis.reaktor.telemetry.vitals

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.navigation.ScreenPresentation
import dev.shibasis.reaktor.telemetry.export.ClientOperationContext
import dev.shibasis.reaktor.telemetry.export.ClientOperations
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

object AppPerformance {
    val LongFrame = 50.milliseconds
    internal val recorder = PerformanceRecorder()

    fun attach(graph: Graph, operations: ClientOperations, ready: () -> Boolean = { true },
               subject: (Node) -> Map<String, String> = { emptyMap() }) {
        recorder.attach(operations, ready, subject)
        graph.onScreenPresented = { recorder.presented(it) }
    }

    fun longFrame(duration: Duration) = recorder.longFrame(duration)

    fun webVital(name: String, value: Duration) = recorder.webVital(name, value)

    fun flush() = recorder.flush()
}

internal class PerformanceRecorder(
    private val uptime: () -> Duration? = ::processUptime,
    private val time: TimeSource = TimeSource.Monotonic,
    private val clock: Clock = Clock.System,
) {
    private class Vital(val name: String, val duration: Duration, val subject: Map<String, String>,
                        val parent: ClientOperationContext?, val ended: Instant)

    private val lock = SynchronizedObject()
    private val held = ArrayDeque<Vital>()
    @Volatile private var operations: ClientOperations? = null
    @Volatile private var ready: () -> Boolean = { true }
    @Volatile private var subject: (Node) -> Map<String, String> = { emptyMap() }
    @Volatile private var screen: Pair<String, Map<String, String>> = "/" to emptyMap()
    private var startupMeasured = false
    private var longFrameTokens = LongFrameBurst
    private var refilled = time.markNow()

    fun attach(operations: ClientOperations, ready: () -> Boolean, subject: (Node) -> Map<String, String>) {
        this.ready = ready
        this.subject = subject
        this.operations = operations
        flush()
    }

    fun presented(presentation: ScreenPresentation) {
        val attributes = subject(presentation.node)
        screen = presentation.route to attributes
        val vitals = buildList {
            if (!startupMeasured) {
                startupMeasured = true
                uptime()?.takeIf { it <= StartupCeiling }?.let { add(vital("ui.startup/cold", it, attributes)) }
            }
            presentation.sinceNavigation?.takeIf { it <= ScreenLoadCeiling }?.let {
                add(vital("ui.screen_load${presentation.route}", it, attributes, presentation.navigation?.context?.get(ClientOperationContext)))
            }
        }
        record(vitals)
    }

    fun longFrame(duration: Duration) {
        val allowed = synchronized(lock) {
            longFrameTokens = minOf(LongFrameBurst, longFrameTokens + refilled.elapsedNow() / LongFrameRefill)
            refilled = time.markNow()
            (longFrameTokens >= 1).also { if (it) longFrameTokens -= 1 }
        }
        val (route, attributes) = screen
        if (allowed) record(listOf(vital("ui.long_frame$route", duration, attributes)))
    }

    fun webVital(name: String, value: Duration) = record(listOf(vital("web.vital/$name", value, screen.second)))

    fun flush() = record(emptyList())

    private fun vital(name: String, duration: Duration, subject: Map<String, String>, parent: ClientOperationContext? = null) =
        Vital(name.take(128), duration, subject, parent, clock.now())

    private fun record(vitals: List<Vital>) {
        val target = operations
        val due = synchronized(lock) {
            held.addAll(vitals)
            val now = clock.now()
            held.removeAll { now - it.ended > HeldUntilReady }
            while (held.size > HeldLimit) held.removeFirst()
            if (target == null || !ready()) emptyList() else held.toList().also { held.clear() }
        }
        due.forEach { target?.record(it.name, it.duration, it.subject, it.parent, it.ended) }
    }

    private companion object {
        val StartupCeiling = 60.seconds
        val ScreenLoadCeiling = 30.seconds
        val HeldUntilReady = 15.seconds
        const val HeldLimit = 32
        const val LongFrameBurst = 10.0
        val LongFrameRefill = 6.seconds
    }
}
