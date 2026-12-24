package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.telemetry.export.ExportFailure
import dev.shibasis.reaktor.telemetry.export.ExportReadiness
import dev.shibasis.reaktor.telemetry.export.OtlpSpanExporter
import dev.shibasis.reaktor.telemetry.export.ReadinessReporting
import dev.shibasis.reaktor.telemetry.export.RecordingTransport
import dev.shibasis.reaktor.telemetry.export.createReaktorOpenTelemetry
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalApi::class)
class SpanExportReadinessTest {
    @Test
    fun anExporterWithNoDestinationIsNotConfiguredRatherThanFailing() = runTest {
        val exporter = Unconfigured(OtlpSpanExporter(RecordingTransport(accept = false)))
        val installation = createReaktorOpenTelemetry("svc", exporter, backgroundScope)
        val tracer = installation.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0")

        repeat(3) { tracer.startSpan("op$it").end() }
        installation.flush()

        val health = installation.health
        assertEquals(3, health.accepted)
        assertEquals(0, health.failed)
        assertEquals(3, health.unconfigured)
        assertTrue(health.healthy)
        assertFalse(health.configured)
        assertEquals(ExportReadiness.NotConfigured(REASON), health.readiness)
        assertNull(health.lastFailure)
    }

    @Test
    fun aConfiguredExporterThatRejectsIsAFailureAndSaysHow() = runTest {
        val installation = createReaktorOpenTelemetry("svc", RecordingTransport(accept = false), backgroundScope)
        val tracer = installation.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0")

        tracer.startSpan("op").end()
        installation.flush()

        val health = installation.health
        assertEquals(1, health.failed)
        assertEquals(0, health.unconfigured)
        assertEquals(ExportFailure.Rejected, health.lastFailure)
        assertTrue(health.configured)
    }

    @Test
    fun aThrowingExporterIsClassifiedByTypeWithoutItsMessage() = runTest {
        val installation = createReaktorOpenTelemetry("svc", Throwing(), backgroundScope)
        val tracer = installation.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0")

        tracer.startSpan("op").end()
        installation.flush()

        val health = installation.health
        assertEquals(1, health.failed)
        assertEquals(ExportFailure.Threw("IllegalStateException"), health.lastFailure)
        assertFalse("synthetic" in health.toString())
    }

    @Test
    fun anOwnerCanSayWhereReadinessComesFromAfterInstalling() = runTest {
        var reason: String? = REASON
        val installation = createReaktorOpenTelemetry("svc", RecordingTransport(accept = false), backgroundScope)
        installation.processor.readinessFrom { reason?.let { ExportReadiness.NotConfigured(it) } ?: ExportReadiness.Ready }
        val tracer = installation.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0")

        tracer.startSpan("first").end()
        installation.flush()
        assertEquals(1, installation.health.unconfigured)
        assertEquals(0, installation.health.failed)

        reason = null
        tracer.startSpan("second").end()
        installation.flush()
        assertEquals(1, installation.health.failed)
        assertEquals(ExportReadiness.Ready, installation.health.readiness)
    }

    @Test
    fun aConfiguredInstallFailsNothingAndExportsEveryAcceptedSpanNotQueuedOrDropped() = runTest {
        val installation = createReaktorOpenTelemetry("svc", RecordingTransport(), backgroundScope)
        val tracer = installation.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0")

        repeat(136) { tracer.startSpan("op$it").end() }
        installation.flush()

        val health = installation.health
        assertEquals(136, health.accepted)
        assertEquals(0, health.failed)
        assertEquals(health.accepted - health.queued - health.dropped, health.exported)
    }

    private class Unconfigured(delegate: SpanExporter) : SpanExporter by delegate, ReadinessReporting {
        override val readiness: ExportReadiness = ExportReadiness.NotConfigured(REASON)
    }

    private class Throwing : SpanExporter {
        override suspend fun export(spans: List<SpanData>): OperationResultCode = error("synthetic endpoint")

        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    private companion object {
        const val REASON = "Exporter not configured"
    }
}
