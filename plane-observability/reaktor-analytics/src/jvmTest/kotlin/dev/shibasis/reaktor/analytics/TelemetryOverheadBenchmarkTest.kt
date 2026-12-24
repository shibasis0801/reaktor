package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.withDefinitionIdentity
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelemetryOverheadBenchmarkTest {
    private val app = AnalyticsApp(name = "example", contracts = emptySet(), properties = emptySet(),
        preAuthEvents = setOf(AnalyticsEvents.FIRST_OPEN), anonymousProperties = emptySet())
    private val storage = MemoryObjectDatabase().store("telemetry_benchmark")

    @Test fun recordsAlternatingEnabledDisabledAndEncodingSamples() = runBlocking {
        val report = measureTelemetryOverhead(app, "jvm", "test", "dev", { storage }, rounds = 21, operationsPerRound = 200, persist = false)
        val stages = report.samples.associateBy { it.stage }
        assertEquals(setOf("span_convert", "span_convert_encode", "queue_encode_1", "queue_encode_50", "queue_encode_500"), stages.keys)
        assertTrue(report.samples.all { it.nanosPerOperation.size == 21 && it.nanosPerOperation.all { value -> value >= 0 && value.isFinite() } })
        assertEquals(21, stages.getValue("span_convert").pairedDisabledNanos.size)
        assertTrue(report.encodedBytes > 0)
        val output = File("build/reports/telemetry/overhead-jvm.json")
        output.parentFile.mkdirs()
        output.writeText(json.encodeToString(TelemetryOverheadReport.serializer(), report))
    }

    @Test fun measuresGraphDefinitionAndItsQueuePersistencePayloadSeparately() = runBlocking {
        val graph = GraphShape(emptyList(), emptyList(), emptyList(), emptyList()).withDefinitionIdentity()
        val report = measureTelemetryOverhead(app, "jvm", "test", "dev", { storage }, rounds = 3, operationsPerRound = 1, persist = false, graph = graph)
        val stages = report.samples.associateBy { it.stage }
        assertTrue(setOf("graph_encode", "graph_definition_encode", "queue_encode_with_graph_1",
            "queue_encode_with_graph_50", "queue_encode_with_graph_500").all { it in stages })
        assertTrue(report.samples.all { it.nanosPerOperation.size == 3 && it.nanosPerOperation.all { value -> value >= 0 && value.isFinite() } })
        val output = File("build/reports/telemetry/overhead-graph-jvm.json")
        output.parentFile.mkdirs()
        output.writeText(json.encodeToString(TelemetryOverheadReport.serializer(), report))
    }
}
