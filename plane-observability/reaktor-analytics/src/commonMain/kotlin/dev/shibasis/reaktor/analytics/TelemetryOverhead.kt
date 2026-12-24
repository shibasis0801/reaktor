package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.definitionArtifact
import dev.shibasis.reaktor.db.core.ObjectStore
import dev.shibasis.reaktor.performance.ReaktorPerformanceCollector
import dev.shibasis.reaktor.performance.ReaktorPerformanceDomain
import dev.shibasis.reaktor.performance.ReaktorPerformanceReport
import dev.shibasis.reaktor.performance.ReaktorPerformanceScope
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.ServiceExecutionPhase
import dev.shibasis.reaktor.service.ServiceSpan
import dev.shibasis.reaktor.service.SpanSink
import dev.shibasis.reaktor.telemetry.export.ClientOperations
import dev.shibasis.reaktor.telemetry.export.createClientServiceTelemetry
import dev.shibasis.reaktor.telemetry.port.ReaktorAttributes
import io.opentelemetry.kotlin.ExperimentalApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlin.math.ceil

@Serializable
@SerialName("reaktor.analytics.TelemetryOverheadSample")
data class TelemetryOverheadSample(val stage: String, val nanosPerOperation: List<Double>, val pairedDisabledNanos: List<Double> = emptyList())

@Serializable
@SerialName("reaktor.analytics.TelemetryOverheadReport")
data class TelemetryOverheadReport(val performance: ReaktorPerformanceReport, val operationsPerRound: Int, val samples: List<TelemetryOverheadSample>, val encodedBytes: Long)

@OptIn(ExperimentalApi::class)
suspend fun measureTelemetryOverhead(app: AnalyticsApp, platform: String, build: String, environment: String, storage: () -> ObjectStore,
    rounds: Int = 21, operationsPerRound: Int = 200, persist: Boolean = true, graph: GraphShape? = null, graphCaptureNanos: List<Double> = emptyList()): TelemetryOverheadReport = withContext(Dispatchers.Default) {
    require(rounds > 0 && operationsPerRound > 0)
    val collector = ReaktorPerformanceCollector("${app.name}-telemetry-overhead")
    val scope = ReaktorPerformanceScope(module = "app", service = "telemetry", attributes = mapOf(
        "platform" to platform, "build" to build,
        "environment" to environment, "measurement" to "in_process_microbenchmark",
        "network" to "excluded", "allocation" to "not_measured") +
          graph?.let { mapOf("graph_digest" to it.definitionDigest) }.orEmpty())
    val samples = mutableListOf<TelemetryOverheadSample>()
    var consumed = 0L
    var encodedBytes = 0L
    val attributes = mapOf(ReaktorAttributes.ContractId to "${app.name}.telemetry.benchmark", ServiceCall.SessionAttribute to "benchmark",
        ServiceCall.EnvironmentAttribute to "dev", ServiceCall.BuildAttribute to build)
    val noop = createClientServiceTelemetry("benchmark", SpanSink { consumed++ })
    val disabled = ClientOperations(noop, { attributes }, enabled = { false })
    val trace = ClientOperations(noop, { attributes })
    val encoding = ClientOperations(createClientServiceTelemetry("benchmark", SpanSink { span ->
        encodedBytes += json.encodeToString(ServiceSpan.serializer(), span).encodeToByteArray().size
    }), { attributes })
    fun timed(action: () -> Unit): Double {
        val start = TimeSource.Monotonic.markNow()
        repeat(operationsPerRound) { action() }
        return start.elapsedNow().inWholeNanoseconds.toDouble() / operationsPerRound
    }
    fun collect(name: String, values: List<Double>, baseline: List<Double> = emptyList()) {
        samples += TelemetryOverheadSample(name, values, baseline)
        val ordered = values.sorted()
        collector.metric("$name.p50", ordered[ordered.size / 2], "ns/op", ReaktorPerformanceDomain.Telemetry, scope)
        collector.metric("$name.p95", ordered[ceil(ordered.size * .95).toInt() - 1], "ns/op", ReaktorPerformanceDomain.Telemetry, scope)
    }
    if (graphCaptureNanos.isNotEmpty()) collect("graph_capture", graphCaptureNanos)
    listOf("span_convert" to trace, "span_convert_encode" to encoding).forEach { (name, observed) ->
        repeat(5) { timed { disabled.trace("ui.action") { consumed++ } }; timed { observed.trace("ui.action") { consumed++ } } }
        val off = mutableListOf<Double>()
        val on = mutableListOf<Double>()
        repeat(rounds) { round ->
            val baseline = { off += timed { disabled.trace("ui.action") { consumed++ } } }
            val enabled = { on += timed { observed.trace("ui.action") { consumed++ } } }
            if (round % 2 == 0) { baseline(); enabled() } else { enabled(); baseline() }
        }
        collect(name, on, off)
    }
    val span = ServiceSpan("a".repeat(32), "b".repeat(16), phase = ServiceExecutionPhase.CLIENT, island = "${app.name}-client",
        contract = "${app.name}.ui", operation = "ui.action/PressKernel/Activated", startedMillis = Clock.System.now().toEpochMilliseconds(),
        durationMillis = 1.0, status = 200, applicationSession = "benchmark", environment = "dev", build = build)
    val event = AnalyticsEvent(name = AnalyticsEvents.CLIENT_SERVICE_SPAN, ts = span.startedMillis, sessionId = "benchmark", span = span)
    val definition = graph?.let { shape ->
        listOf("graph_encode" to { shape }, "graph_definition_encode" to { shape.definitionArtifact() }).forEach { (stage, capture) ->
            repeat(3) { json.encodeToString(GraphShape.serializer(), capture()) }
            collect(stage, List(rounds) {
                val start = TimeSource.Monotonic.markNow()
                encodedBytes += json.encodeToString(GraphShape.serializer(), capture()).encodeToByteArray().size
                start.elapsedNow().inWholeNanoseconds.toDouble()
            })
        }
        val retained = shape.definitionArtifact()
        collector.metric("graph_runtime_bytes", json.encodeToString(GraphShape.serializer(), shape).encodeToByteArray().size.toDouble(), "bytes", ReaktorPerformanceDomain.Telemetry, scope)
        collector.metric("graph_definition_bytes", json.encodeToString(GraphShape.serializer(), retained).encodeToByteArray().size.toDouble(), "bytes", ReaktorPerformanceDomain.Telemetry, scope)
        retained
    }
    val graphCases = listOf("" to emptyList<GraphShape>()) + definition?.let { listOf("_with_graph" to listOf(it)) }.orEmpty()
    listOf(1, 50, 500).forEach { size ->
      graphCases.forEach { (suffix, definitions) ->
        val snapshot = AnalyticsQueueSnapshot(events = List(size) { event.copy(id = "benchmark-$it") }, installation = "benchmark", graphDefinitions = definitions)
        repeat(3) { json.encodeToString(AnalyticsQueueSnapshot.serializer(), snapshot) }
        val values = List(rounds) {
            val start = TimeSource.Monotonic.markNow()
            encodedBytes += json.encodeToString(AnalyticsQueueSnapshot.serializer(), snapshot).encodeToByteArray().size
            start.elapsedNow().inWholeNanoseconds.toDouble()
        }
        collect("queue_encode${suffix}_$size", values)
        if (persist) {
            val store = AnalyticsQueueStore(storage().state("telemetry_benchmark_v1"))
            try {
                store.save(snapshot)
                val writes = List(rounds.coerceAtMost(7)) {
                    val start = TimeSource.Monotonic.markNow()
                    store.save(snapshot)
                    start.elapsedNow().inWholeNanoseconds.toDouble()
                }
                collect("queue_persist${suffix}_$size", writes)
            } finally {
                store.save(AnalyticsQueueSnapshot())
            }
        }
      }
    }
    collector.metric("encoded_bytes", encodedBytes.toDouble(), "bytes", ReaktorPerformanceDomain.Telemetry, scope)
    collector.metric("consumed", consumed.toDouble(), "count", ReaktorPerformanceDomain.Telemetry, scope)
    TelemetryOverheadReport(collector.report(), operationsPerRound, samples, encodedBytes)
}
