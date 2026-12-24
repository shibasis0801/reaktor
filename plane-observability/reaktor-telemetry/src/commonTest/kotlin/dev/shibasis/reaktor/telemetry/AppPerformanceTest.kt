package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Route
import dev.shibasis.reaktor.graph.core.node.RouteBinding
import dev.shibasis.reaktor.graph.navigation.NavigationActivation
import dev.shibasis.reaktor.graph.navigation.Payload
import dev.shibasis.reaktor.graph.navigation.ScreenPresentation
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.SpanBuffer
import dev.shibasis.reaktor.telemetry.export.ClientOperations
import dev.shibasis.reaktor.telemetry.export.captureClientOperation
import dev.shibasis.reaktor.telemetry.export.createClientServiceTelemetry
import dev.shibasis.reaktor.telemetry.port.ReaktorAttributes
import dev.shibasis.reaktor.telemetry.vitals.PerformanceRecorder
import io.opentelemetry.kotlin.ExperimentalApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

@OptIn(ExperimentalApi::class)
class AppPerformanceTest {
    private val spans = SpanBuffer()
    private val operations = ClientOperations(createClientServiceTelemetry("client", spans), {
        mapOf(ReaktorAttributes.ContractId to "test.ui", ServiceCall.SessionAttribute to "session",
            ServiceCall.EnvironmentAttribute to "dev", ServiceCall.BuildAttribute to "fixture")
    })
    private val time = TestTimeSource()
    private var now = Instant.fromEpochMilliseconds(1_800_000_000_000)
    private val clock = object : Clock { override fun now() = this@AppPerformanceTest.now }
    private var ready = false
    private val graph = run { Reaktor.web(); Graph(label = "performance") }
    private val home = graph.Route("/home") { RouteBinding(Payload()) }
    private val subject = mapOf(ReaktorAttributes.NodeId to "home")

    @AfterTest fun close() = graph.close()

    private fun recorder(uptime: Duration? = 1_200.milliseconds) =
        PerformanceRecorder({ uptime }, time, clock).also { it.attach(operations, { ready }, { subject }) }

    private fun screen(route: String, context: CoroutineContext? = null): ScreenPresentation =
        ScreenPresentation(graph, home, route, context?.let { NavigationActivation(null, it, time.markNow()) })

    private fun recorded() = spans.snapshot().map { it.operation to it.durationMillis }

    @Test fun coldStartWaitsUntilTheAppIsReadyAndIsRecordedOnce() {
        val vitals = recorder()
        vitals.presented(screen("/home"))
        assertEquals(emptyList(), recorded())
        ready = true
        vitals.flush()
        vitals.presented(screen("/home"))
        assertEquals(listOf("ui.startup/cold" to 1200.0), recorded())
        assertEquals("home", spans.snapshot().single().node)
        assertEquals(now.toEpochMilliseconds() - 1200, spans.snapshot().single().startedMillis)
    }

    @Test fun screenLoadsRunFromTheNavigationToTheFirstFrameUnderTheTap() {
        ready = true
        val vitals = recorder(uptime = null)
        val tap = operations.trace("ui.action/open/click") { requireNotNull(captureClientOperation()) }
        val activation = NavigationActivation(null, tap.context, time.markNow())
        time += 340.milliseconds
        vitals.presented(ScreenPresentation(graph, home, "/circles/{id}", activation))
        val loads = spans.snapshot().filter { it.operation.startsWith("ui.screen_load") }
        assertEquals(listOf("ui.screen_load/circles/{id}" to 340.0), loads.map { it.operation to it.durationMillis })
        assertEquals(tap.span.spanContext.spanId, loads.single().parentId)
    }

    @Test fun longFramesSpendABoundedBudgetOnTheVisibleScreen() {
        ready = true
        val vitals = recorder(uptime = null)
        vitals.presented(screen("/plans"))
        repeat(25) { vitals.longFrame(80.milliseconds) }
        assertEquals(10, recorded().count { it == "ui.long_frame/plans" to 80.0 })
        time += 12.seconds
        repeat(5) { vitals.longFrame(720.milliseconds) }
        assertEquals(2, recorded().count { it == "ui.long_frame/plans" to 720.0 })
        vitals.webVital("inp", 240.milliseconds)
        assertEquals(1, recorded().count { it == "web.vital/inp" to 240.0 })
    }

    @Test fun heldVitalsExpireWhenTheAppNeverBecomesReady() {
        val vitals = recorder()
        vitals.presented(screen("/entry", EmptyCoroutineContext))
        now += 16.seconds
        ready = true
        vitals.flush()
        assertEquals(emptyList(), recorded())
    }
}
