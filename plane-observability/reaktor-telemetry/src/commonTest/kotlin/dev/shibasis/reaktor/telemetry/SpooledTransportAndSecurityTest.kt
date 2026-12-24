package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.telemetry.export.OtlpEndpoint
import dev.shibasis.reaktor.telemetry.export.SpanBatchTransport
import dev.shibasis.reaktor.telemetry.genai.CoverageStatus
import dev.shibasis.reaktor.telemetry.genai.GenAiAttributes
import dev.shibasis.reaktor.telemetry.genai.GenAiCallOutcome
import dev.shibasis.reaktor.telemetry.genai.GenAiCallSpec
import dev.shibasis.reaktor.telemetry.genai.GenAiOperation
import dev.shibasis.reaktor.telemetry.genai.ObservedCoverage
import dev.shibasis.reaktor.telemetry.genai.traceGenAiCall
import dev.shibasis.reaktor.telemetry.spool.Crc32c
import dev.shibasis.reaktor.telemetry.spool.MemorySpoolStore
import dev.shibasis.reaktor.telemetry.spool.SpoolFraming
import dev.shibasis.reaktor.telemetry.spool.SpoolPolicy
import dev.shibasis.reaktor.telemetry.spool.SpoolSegmentStore
import dev.shibasis.reaktor.telemetry.spool.SpooledTransport
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.SpanKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpooledTransportAndSecurityTest {

    @Test
    fun crc32cMatchesIscsiStandardVector() {
        val computed = Crc32c.compute("123456789".encodeToByteArray()).toUInt()
        assertEquals(0xE3069283u, computed)
    }

    @Test
    fun spooledTransportRecoversValidFramesPastCorruptedTailAndDeduplicates() = runTest {
        val store = MemorySpoolStore()
        var now = 1_000L
        var accept = false
        val delivered = mutableListOf<String>()
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                if (!accept) return false
                delivered += body
                return true
            }
        }
        val firstInstance = SpooledTransport(downstream, store, clockMillis = { now })
        assertTrue(firstInstance.send("""{"batch":1}"""))
        assertTrue(firstInstance.send("""{"batch":1}"""))
        assertTrue(firstInstance.send("""{"batch":2}"""))
        assertEquals(1L, firstInstance.status.deduplicatedBatches)
        assertTrue(delivered.isEmpty())

        val segmentId = store.listSegmentIds().single()
        store.corruptTail(segmentId, byteArrayOf(0x52, 0x4B, 0x53, 0x50, 0x00, 0x01, 0x02))

        accept = true
        val recovered = SpooledTransport(downstream, store, clockMillis = { now })
        assertEquals(7L, recovered.status.corruptedTailBytesRecovered)
        assertTrue(recovered.send("""{"batch":1}"""), "duplicate after crash recovery must be deduplicated")
        val drained = recovered.drain(force = true)
        assertEquals(2, drained.delivered)
        assertEquals(0, drained.remainingSegments)
        assertEquals(listOf("""{"batch":1}""", """{"batch":2}"""), delivered)
    }

    @Test
    fun spooledTransportAppliesExponentialBackoffCappedAtFiveMinutes() = runTest {
        val store = MemorySpoolStore()
        var now = 10_000L
        var attempts = 0
        val failing = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                attempts++
                return false
            }
        }
        val policy = SpoolPolicy(initialBackoffMillis = 60_000L, maxBackoffMillis = 300_000L)
        val transport = SpooledTransport(failing, store, policy, clockMillis = { now })

        transport.send("""{"b":1}""")
        assertEquals(1, attempts)
        assertEquals(60_000L, transport.status.currentBackoffMillis)

        now += 30_000L
        assertTrue(transport.drain().backedOff)
        assertEquals(1, attempts, "must not hammer downstream during backoff")

        now += 30_000L
        transport.drain()
        assertEquals(2, attempts)
        assertEquals(120_000L, transport.status.currentBackoffMillis)

        now += 120_000L
        transport.drain()
        assertEquals(240_000L, transport.status.currentBackoffMillis)

        now += 240_000L
        transport.drain()
        assertEquals(300_000L, transport.status.currentBackoffMillis, "backoff must cap at 5 minutes")

        now += 300_000L
        transport.drain()
        assertEquals(300_000L, transport.status.currentBackoffMillis)
    }

    @Test
    fun spooledTransportEnforcesSizeAndAgeCaps() = runTest {
        val store = MemorySpoolStore()
        var now = 1_000L
        var accept = false
        val delivered = mutableListOf<String>()
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                if (!accept) return false
                delivered += body
                return true
            }
        }
        val policy = SpoolPolicy(maxSegmentBytes = 64L, maxTotalBytes = 128L, maxAgeMillis = 5_000L)
        val transport = SpooledTransport(downstream, store, policy, clockMillis = { now })

        repeat(4) { idx ->
            assertTrue(transport.send("payload-$idx-" + "x".repeat(25)))
            now += 100L
        }
        assertTrue(transport.status.evictedSegments > 0L, "oldest segments must be evicted past maxTotalBytes")

        now += 10_000L
        accept = true
        val drained = transport.drain(force = true)
        assertEquals(0, drained.delivered)
        assertTrue(drained.expired > 0, "stale frames past maxAgeMillis must expire")
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun aBatchWhoseFrameCouldNeverFitASegmentIsRefusedBeforeItCanEvictBatchesStillOwed() = runTest {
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
        val policy = SpoolPolicy(maxSegmentBytes = 64L, maxTotalBytes = 128L)
        val transport = SpooledTransport(downstream, store, policy, clockMillis = { 1_000L })
        val owed = listOf("a".repeat(44), "b".repeat(44))
        owed.forEach { assertTrue(transport.send(it), "a frame of exactly maxSegmentBytes fits") }
        val spooled = store.listSegmentIds().associateWith { store.read(it).toList() }

        assertFalse(transport.send("c".repeat(45)))
        assertFalse(transport.send("d".repeat(4_096)))

        assertEquals(spooled, store.listSegmentIds().associateWith { store.read(it).toList() })
        assertEquals(2L, transport.status.oversizedBatches)
        assertEquals(2L, transport.status.spooledBatches)
        assertEquals(0L, transport.status.evictedSegments)
        accept = true
        assertTrue(transport.close())
        assertEquals(owed, delivered)
    }

    @Test
    fun closeIsCleanOnlyOnceEveryOwedBatchHasBeenDelivered() = runTest {
        val store = MemorySpoolStore()
        var accept = false
        var downstreamCloses = 0
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean = accept

            override suspend fun close(): Boolean {
                downstreamCloses++
                return true
            }
        }
        val offline = SpooledTransport(downstream, store, clockMillis = { 1_000L })
        assertTrue(offline.send("""{"batch":1}"""))

        assertFalse(offline.close(), "a batch still in the spool is not a clean close")
        assertEquals(1, store.listSegmentIds().size)

        accept = true
        val restarted = SpooledTransport(downstream, store, clockMillis = { 1_000L })
        assertTrue(restarted.close())
        assertTrue(store.listSegmentIds().isEmpty())
        assertEquals(2, downstreamCloses)
    }

    @Test
    fun aPartlyDeliveredSegmentIsReplacedInOneStepWithExactlyTheFramesStillOwed() = runTest {
        val memory = MemorySpoolStore()
        val writes = mutableListOf<String>()
        val store = object : SpoolSegmentStore by memory {
            override fun append(segmentId: Long, frameBytes: ByteArray) {
                writes += "append"
                memory.append(segmentId, frameBytes)
            }

            override fun delete(segmentId: Long) {
                writes += "delete"
                memory.delete(segmentId)
            }

            override fun replace(segmentId: Long, bytes: ByteArray) {
                writes += "replace"
                memory.replace(segmentId, bytes)
            }
        }
        var deliverable = 0
        val delivered = mutableListOf<String>()
        val downstream = object : SpanBatchTransport {
            override suspend fun send(body: String): Boolean {
                if (deliverable == 0) return false
                deliverable--
                delivered += body
                return true
            }
        }
        val batches = (1..3).map { """{"seq":$it}""" }
        val transport = SpooledTransport(downstream, store, clockMillis = { 1_000L })
        batches.forEach { assertTrue(transport.send(it)) }
        writes.clear()

        deliverable = 1
        assertEquals(1, transport.drain(force = true).delivered)

        assertEquals(listOf("replace"), writes)
        val segment = SpoolFraming.decodeAll(memory.read(memory.listSegmentIds().single()))
        assertEquals(batches.drop(1), segment.frames.map { it.body })
        assertEquals(0, segment.corruptedTailBytes)

        deliverable = Int.MAX_VALUE
        assertTrue(SpooledTransport(downstream, store, clockMillis = { 1_000L }).flush())
        assertEquals(batches, delivered)
    }

    @Test
    fun otlpEndpointRejectsLocalhostPrefixBypassAndMalformedHosts() {
        val rejectedUrls = listOf(
            "http://localhost.evil.tld/v1/traces",
            "http://localhost.localdomain:4318/v1/traces",
            "http://localhost@evil.tld/v1/traces",
            "http://user:pass@localhost:4318/v1/traces",
            "http://evil.tld/localhost",
            "http://127.0.0.1.evil.tld/v1/traces",
            "http://otlp.example.com/v1/traces",
            "https://",
            "ftp://localhost:4318/v1/traces",
            "https://collector.example.com/v1/traces bad",
        )
        for (url in rejectedUrls) {
            assertFailsWith<IllegalArgumentException>("URL must be rejected: $url") {
                OtlpEndpoint(url)
            }
        }

        OtlpEndpoint("https://collector.example.com/v1/traces")
        OtlpEndpoint("http://localhost:4318/v1/traces")
        OtlpEndpoint("http://localhost/v1/traces")
        OtlpEndpoint("http://127.0.0.1:4318/v1/traces")
        OtlpEndpoint("http://[::1]:4318/v1/traces")
    }

    @OptIn(ExperimentalApi::class)
    @Test
    fun genAiSpanHelperRecordsSemanticAttributes() = runTest {
        val tracer = RecordingTracer()
        val reply = tracer.traceGenAiCall(
            spec = GenAiCallSpec(
                system = "cloudflare.workers_ai",
                operation = GenAiOperation.CHAT,
                requestModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
                maxTokens = 512,
                temperature = 0.2,
                agentId = "agent-1",
                gatewayId = "gw-prod",
            ),
            extractOutcome = {
                GenAiCallOutcome(
                    responseModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
                    responseId = "resp-42",
                    inputTokens = 120,
                    outputTokens = 45,
                    finishReasons = listOf("stop"),
                    fallbackUsed = true,
                    costUsd = 0.0012,
                )
            },
        ) { "ok" }

        assertEquals("ok", reply)
        val span = tracer.spans.single()
        assertTrue(span.ended)
        assertEquals(SpanKind.CLIENT, span.spanKind)
        assertEquals(StatusData.Ok, span.status)
        assertEquals("cloudflare.workers_ai", span.attributes[GenAiAttributes.SYSTEM])
        assertEquals("chat", span.attributes[GenAiAttributes.OPERATION_NAME])
        assertEquals(120L, span.attributes[GenAiAttributes.USAGE_INPUT_TOKENS])
        assertEquals(45L, span.attributes[GenAiAttributes.USAGE_OUTPUT_TOKENS])
        assertEquals(true, span.attributes[GenAiAttributes.FALLBACK_USED])
        assertEquals("gw-prod", span.attributes[GenAiAttributes.GATEWAY_ID])
    }

    @Test
    fun observedCoverageCalculatesHealthyDegradedAndNoIngressRatios() {
        val healthy = ObservedCoverage.compute(
            observedTargets = setOf("/a", "/b", "/extra-internal"),
            ingressReachableTargets = setOf("/a", "/b"),
        )
        assertEquals(1.0, healthy.ratio)
        assertEquals(CoverageStatus.HEALTHY, healthy.status)
        assertTrue(healthy.unobservedTargets.isEmpty())

        val degraded = ObservedCoverage.compute(
            observedTargets = setOf("/a"),
            ingressReachableTargets = setOf("/a", "/b"),
            minimumThreshold = 0.9,
        )
        assertEquals(0.5, degraded.ratio)
        assertEquals(CoverageStatus.DEGRADED, degraded.status)
        assertEquals(listOf("/b"), degraded.unobservedTargets)

        val noIngress = ObservedCoverage.compute(observed = 0L, ingressReachable = 0L)
        assertEquals(CoverageStatus.NO_INGRESS, noIngress.status)
        assertEquals(0.0, noIngress.ratio)
    }

    @Test
    fun spoolFramingDetectsBitFlipCorruption() {
        val frame = SpoolFraming.encode(1234L, """{"spans":[1]}""")
        val corrupted = frame.copyOf().also { it[it.size - 6] = (it[it.size - 6].toInt() xor 0xFF).toByte() }
        val decoded = SpoolFraming.decodeAll(corrupted)
        assertTrue(decoded.frames.isEmpty())
        assertEquals(frame.size, decoded.corruptedTailBytes)
    }
}
