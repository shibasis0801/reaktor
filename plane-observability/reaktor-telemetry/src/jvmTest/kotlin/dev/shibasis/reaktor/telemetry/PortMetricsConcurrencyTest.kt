package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.portgraph.port.PortCapabilityImpl
import dev.shibasis.reaktor.portgraph.port.registerConsumer
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.telemetry.port.PortMetrics
import dev.shibasis.reaktor.telemetry.port.PortSemantics
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PortMetricsConcurrencyTest {
    private interface Repository

    @Test fun concurrentSeriesKeepExactHistogramsAndSnapshotOrder() {
        val metrics = PortMetrics()
        val port = PortCapabilityImpl().registerConsumer<Repository>("")
        val primary = mapOf(ServiceCall.NodeAttribute to "primary")
        val secondary = mapOf(ServiceCall.NodeAttribute to "secondary")
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val jobs = List(4) {
                workers.submit {
                    start.await()
                    repeat(1_000) { index ->
                        val failed = index % 20 == 0
                        metrics.record(port, if (failed) 2_000_000_000L else 2_000L, failed, PortSemantics.Request, primary)
                        metrics.record(port, 5_000L, false, PortSemantics.Request, secondary)
                    }
                }
            }
            start.countDown()
            jobs.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }

        val snapshot = metrics.snapshot()
        assertEquals(listOf("primary", "secondary"), snapshot.map { it.series.nodeId })
        val (heavy, light) = snapshot
        assertEquals(4_000L, heavy.calls)
        assertEquals(200L, heavy.errors)
        assertEquals(3_800L * 2_000L + 200L * 2_000_000_000L, heavy.totalNanos)
        assertEquals(2_000L, heavy.minNanos)
        assertEquals(2_000_000_000L, heavy.maxNanos)
        assertEquals(2_500L, heavy.quantileNanos(.95))
        assertEquals(10_000_000_000L, heavy.quantileNanos(.99))
        assertEquals(4_000L, light.calls)
        assertEquals(0L, light.errors)
        assertEquals(5_000L, light.quantileNanos(.99))

        metrics.record(port, 5_000L, false, PortSemantics.Request, primary)
        metrics.clear()
        assertTrue(metrics.isEmpty)
        assertTrue(metrics.snapshot().isEmpty())
        assertEquals(4_000L, heavy.buckets.sum())
    }
}
