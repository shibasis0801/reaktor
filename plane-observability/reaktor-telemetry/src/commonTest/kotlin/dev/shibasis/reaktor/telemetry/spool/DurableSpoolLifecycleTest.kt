package dev.shibasis.reaktor.telemetry.spool

import dev.shibasis.reaktor.telemetry.export.ExportReadiness
import dev.shibasis.reaktor.telemetry.export.OtlpSpanExporter
import dev.shibasis.reaktor.telemetry.export.ReadinessReporting
import dev.shibasis.reaktor.telemetry.export.SpanBatchTransport
import dev.shibasis.reaktor.telemetry.export.createReaktorOpenTelemetry
import io.opentelemetry.kotlin.ExperimentalApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DurableSpoolLifecycleTest {

    @Test
    fun unconfiguredDownstreamWithholdsBatchesWithoutBackoffAndDrainsImmediatelyWhenReady() = runTest {
        val store = MemorySpoolStore()
        val delivered = mutableListOf<String>()
        var sendAttempts = 0
        var ready = false
        val downstream = object : SpanBatchTransport, ReadinessReporting {
            override val readiness: ExportReadiness
                get() = if (ready) ExportReadiness.Ready else ExportReadiness.NotConfigured("No OTLP endpoint")

            override suspend fun send(body: String): Boolean {
                sendAttempts++
                if (!ready) return false
                delivered += body
                return true
            }
        }
        var now = 1_000L
        val transport = SpooledTransport(downstream, store, clockMillis = { now })

        assertTrue(transport.send("""{"seq":1}"""))
        assertTrue(transport.send("""{"seq":2}"""))
        assertEquals(0, sendAttempts, "Must not hammer downstream while unconfigured")
        assertEquals(0L, transport.status.currentBackoffMillis, "Unconfigured withholding must not trigger failure backoff")
        assertEquals(2L, transport.status.withheldBatches)
        assertEquals(ExportReadiness.NotConfigured("No OTLP endpoint"), transport.readiness)
        assertEquals("No OTLP endpoint", transport.unavailableReason)
        assertTrue(transport.status.pendingBytes > 0L)

        val withheldDrain = transport.drain()
        assertTrue(withheldDrain.withheld)
        assertFalse(withheldDrain.backedOff)
        assertEquals(0, withheldDrain.delivered)
        assertEquals(0, sendAttempts)

        ready = true
        val liveDrain = transport.drain()
        assertFalse(liveDrain.withheld)
        assertFalse(liveDrain.backedOff)
        assertEquals(2, liveDrain.delivered)
        assertEquals(0, liveDrain.remainingSegments)
        assertEquals(0L, transport.status.pendingBytes)
        assertEquals(listOf("""{"seq":1}""", """{"seq":2}"""), delivered)
    }

    @Test
    fun persistedDedupStorePreventsRedeliveryAcrossProcessRestart() = runTest {
        val store = MemorySpoolStore()
        val dedup = MemoryDedupStore()
        val delivered = mutableListOf<String>()
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                delivered += body
                return true
            }
        }

        val first = SpooledTransport(downstream, store, dedupStore = dedup, clockMillis = { 1_000L })
        assertTrue(first.send("""{"event":"a"}"""))
        assertTrue(first.send("""{"event":"b"}"""))
        assertEquals(listOf("""{"event":"a"}""", """{"event":"b"}"""), delivered)

        val restarted = SpooledTransport(downstream, store, dedupStore = dedup, clockMillis = { 2_000L })
        assertTrue(restarted.send("""{"event":"a"}"""))
        assertTrue(restarted.send("""{"event":"c"}"""))
        assertEquals(1L, restarted.status.deduplicatedBatches)
        assertEquals(listOf("""{"event":"a"}""", """{"event":"b"}""", """{"event":"c"}"""), delivered)
    }

    @Test
    fun reopenedSpoolEnforcesTightenedCapacityOnStartup() = runTest {
        val store = MemorySpoolStore()
        val offline = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean = false
        }
        val generous = SpoolPolicy(maxSegmentBytes = 256L, maxTotalBytes = 1024L)
        val writer = SpooledTransport(offline, store, generous, clockMillis = { 1_000L })
        repeat(6) { idx ->
            assertTrue(writer.send("batch-$idx-" + "z".repeat(30)))
        }
        assertTrue(writer.status.pendingBytes > 120L)

        val tight = SpoolPolicy(maxSegmentBytes = 120L, maxTotalBytes = 120L)
        val reopened = SpooledTransport(offline, store, tight, clockMillis = { 2_000L })
        assertTrue(
            reopened.status.pendingBytes <= 120L,
            "pendingBytes ${reopened.status.pendingBytes} must respect tightened cap",
        )
        assertTrue(reopened.status.evictedSegments > 0L)
    }

    @OptIn(ExperimentalApi::class)
    @Test
    fun otlpSpanExporterPropagatesTransportReadinessToProcessor() = runTest {
        val unconfiguredTransport = object : SpanBatchTransport, ReadinessReporting {
            override val readiness: ExportReadiness = ExportReadiness.NotConfigured("Exporter disabled")
            override suspend fun send(body: String): Boolean = false
        }
        val exporter = OtlpSpanExporter(unconfiguredTransport)
        assertEquals(ExportReadiness.NotConfigured("Exporter disabled"), exporter.readiness)

        val installation = createReaktorOpenTelemetry("svc", unconfiguredTransport, backgroundScope)
        val tracer = installation.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0")
        repeat(4) { tracer.startSpan("op-$it").end() }
        installation.flush()

        val health = installation.health
        assertEquals(4L, health.accepted)
        assertEquals(0L, health.failed)
        assertEquals(4L, health.unconfigured)
        assertFalse(health.configured)
        assertTrue(health.healthy)
    }
}
