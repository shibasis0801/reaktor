package dev.shibasis.reaktor.telemetry.owner

import dev.shibasis.reaktor.telemetry.export.DurableSpoolConfig
import dev.shibasis.reaktor.telemetry.export.SpanBatchTransport
import dev.shibasis.reaktor.telemetry.export.TelemetryResourceSpec
import dev.shibasis.reaktor.telemetry.export.createReaktorOpenTelemetry
import dev.shibasis.reaktor.telemetry.export.createSpooledOpenTelemetry
import dev.shibasis.reaktor.telemetry.spool.MemorySpoolStore
import dev.shibasis.reaktor.telemetry.spool.SpooledTransport
import io.opentelemetry.kotlin.ExperimentalApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalApi::class)
class ActiveTelemetryOwnersTest {

    @Test
    fun unifiesMultipleOwnersSharingOneDurableSpoolWithoutDoubleCounting() = runTest {
        val store = MemorySpoolStore()
        var accept = false
        val delivered = mutableListOf<String>()
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                if (!accept) return false
                delivered += body
                return true
            }
        }
        val sharedSpool = SpooledTransport(downstream, store, clockMillis = { 1_000L })
        val workbench = createReaktorOpenTelemetry(
            serviceName = "reaktor-workbench",
            transport = sharedSpool,
            scope = backgroundScope,
            snapshotId = "snap-1",
            activationId = "desk-1",
        )
        val kernel = createReaktorOpenTelemetry(
            serviceName = "reaktor-kernel",
            transport = sharedSpool,
            scope = backgroundScope,
            snapshotId = "snap-1",
            activationId = "host-1",
        )

        val owners = ActiveTelemetryOwners()
        owners.register(TelemetryOwnerMeta("workbench", "reaktor-workbench", "snap-1", "desk-1"), workbench)
        owners.register(TelemetryOwnerMeta("kernel", "reaktor-kernel", "snap-1", "host-1"), kernel)

        workbench.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0").startSpan("ui.open").end()
        kernel.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0").startSpan("op.exec").end()
        assertTrue(owners.flushAll() || sharedSpool.status.pendingSegments == 1)

        val offlineSnap = owners.snapshot()
        assertEquals(2, offlineSnap.owners.size)
        assertEquals(2L, offlineSnap.totalAccepted)
        assertEquals(1, offlineSnap.totalPendingSegments, "Shared spool must not be double-counted")
        assertEquals(sharedSpool.status.pendingBytes, offlineSnap.totalPendingBytes)
        assertEquals(2L, offlineSnap.totalSpooledBatches)

        accept = true
        val drained = owners.drainAll(force = true)
        assertEquals(1, drained.size, "Shared spool must be drained once per unique instance")
        assertEquals(2, drained.values.single().delivered)
        assertEquals(2, delivered.size)

        val onlineSnap = owners.snapshot()
        assertEquals(0, onlineSnap.totalPendingSegments)
        assertEquals(0L, onlineSnap.totalPendingBytes)
        assertTrue(onlineSnap.healthy)
        assertTrue(owners.shutdownAll())
        assertTrue(owners.ownerIds.isEmpty())
    }

    @Test
    fun replacingAnOwnerShutsDownTheSupersededInstallation() = runTest {
        val delivered = mutableListOf<String>()
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                delivered += body
                return true
            }
        }
        val first = createSpooledOpenTelemetry(
            resource = TelemetryResourceSpec("svc-a", snapshotId = "v1"),
            downstream = downstream,
            spoolConfig = DurableSpoolConfig(MemorySpoolStore(), clockMillis = { 1_000L }),
            scope = backgroundScope,
        )
        val second = createSpooledOpenTelemetry(
            resource = TelemetryResourceSpec("svc-a", snapshotId = "v2"),
            downstream = downstream,
            spoolConfig = DurableSpoolConfig(MemorySpoolStore(), clockMillis = { 2_000L }),
            scope = backgroundScope,
        )

        val owners = ActiveTelemetryOwners()
        owners.register(TelemetryOwnerMeta("svc", "svc-a", snapshotId = "v1"), first)
        owners.register(TelemetryOwnerMeta("svc", "svc-a", snapshotId = "v2"), second)

        first.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0").startSpan("after-replace").end()
        assertEquals(1L, first.health.dropped, "Replaced owner must have been shut down")

        second.openTelemetry.tracerProvider.getTracer("reaktor", "1.0.0").startSpan("live-span").end()
        assertTrue(owners.flushAll())
        assertEquals(1L, second.health.exported)
        assertNotNull(owners["svc"])

        assertTrue(owners.unregister("svc"))
        assertNull(owners["svc"])
        assertFalse(owners.unregister("svc"))
    }
}
