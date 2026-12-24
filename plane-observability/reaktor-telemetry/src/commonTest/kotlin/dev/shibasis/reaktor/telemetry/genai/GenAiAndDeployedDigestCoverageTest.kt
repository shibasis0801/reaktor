package dev.shibasis.reaktor.telemetry.genai

import dev.shibasis.reaktor.service.ServiceExecutionPhase
import dev.shibasis.reaktor.service.ServiceSpan
import dev.shibasis.reaktor.telemetry.RecordingTracer
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalApi::class)
class GenAiAndDeployedDigestCoverageTest {

    @Test
    fun genAiSpanComputesTotalTokensRecordsCacheMetricsCorrelationAndRedactsErrors() = runTest {
        val tracer = RecordingTracer()
        val reply = tracer.traceGenAiCall(
            spec = GenAiCallSpec(
                system = "openai",
                operation = GenAiOperation.CHAT,
                requestModel = "gpt-5",
                agentId = "agent-7",
                conversationId = "conv-42",
                graphDigest = "sha256:live-release",
                nodeId = "node.ai.chat",
            ),
            extractOutcome = {
                GenAiCallOutcome(
                    responseModel = "gpt-5-2026",
                    inputTokens = 200,
                    outputTokens = 80,
                    cacheReadInputTokens = 120,
                    cacheCreationInputTokens = 30,
                    timeToFirstTokenMs = 142.5,
                    finishReasons = listOf("stop"),
                )
            },
        ) { "done" }

        assertEquals("done", reply)
        val okSpan = tracer.spans.single()
        assertEquals(SpanKind.CLIENT, okSpan.spanKind)
        assertEquals(280L, okSpan.attributes[GenAiAttributes.USAGE_TOTAL_TOKENS])
        assertEquals(120L, okSpan.attributes[GenAiAttributes.USAGE_CACHE_READ_INPUT_TOKENS])
        assertEquals(30L, okSpan.attributes[GenAiAttributes.USAGE_CACHE_CREATION_INPUT_TOKENS])
        assertEquals(142.5, okSpan.attributes[GenAiAttributes.TIME_TO_FIRST_TOKEN_MS])
        assertEquals("conv-42", okSpan.attributes[GenAiAttributes.CONVERSATION_ID])
        assertEquals("sha256:live-release", okSpan.attributes[GenAiAttributes.GRAPH_DIGEST])
        assertEquals("node.ai.chat", okSpan.attributes[GenAiAttributes.NODE_ID])
        assertNotNull(okSpan.attributes[GenAiAttributes.DURATION_NANOS])

        assertFailsWith<IllegalStateException> {
            tracer.traceGenAiCall(
                spec = GenAiCallSpec("openai", GenAiOperation.EXECUTE_TOOL, "tool-runner", toolName = "search"),
            ) {
                error("secret prompt body sk-live-999")
            }
        }
        val errSpan = tracer.spans.last()
        assertEquals(SpanKind.INTERNAL, errSpan.spanKind)
        assertEquals("IllegalStateException", errSpan.attributes[GenAiAttributes.ERROR_TYPE])
        assertEquals(StatusData.Error("IllegalStateException"), errSpan.status)
        assertFalse(errSpan.attributes.values.any { "secret prompt" in it.toString() || "sk-live" in it.toString() })
        assertTrue(errSpan.ended)
    }

    @Test
    fun deployedDigestCoverageExcludesStaleDigestsUnattributedAndOutOfWindowSpans() {
        val targets = listOf(
            CoverageTarget("node.feed", deployedDigest = "digest-v2", kind = "Service"),
            CoverageTarget("node.chat", deployedDigest = "digest-v2", kind = "Service"),
            CoverageTarget("node.auth", deployedDigest = "digest-v2", kind = "Service"),
        )
        val windowEnd = 100_000L
        val samples = listOf(
            ObservedSpanSample("node.feed", "digest-v2", windowEnd - 1_000L),
            ObservedSpanSample("node.chat", "digest-v1-old", windowEnd - 500L),
            ObservedSpanSample("node.auth", "", windowEnd - 500L),
            ObservedSpanSample("", "digest-v2", windowEnd - 500L),
            ObservedSpanSample("node.chat", "digest-v2", windowEnd - 90_000L),
            ObservedSpanSample("node.internal-off-ingress", "digest-v2", windowEnd - 200L),
        )
        val query = DeployedDigestCoverageQuery(
            windowEndMillis = windowEnd,
            nowMillis = windowEnd + 5_000L,
            horizonMillis = 60_000L,
            staleAfterMillis = 30_000L,
            minimumThreshold = 0.90,
        )

        val result = ObservedCoverage.computeDeployedDigest(targets, samples, query)
        assertEquals(DigestCoverageQualification.QUALIFIED, result.qualification)
        assertEquals(1L, result.report.observed)
        assertEquals(3L, result.report.ingressReachable)
        assertEquals(CoverageStatus.DEGRADED, result.report.status)
        assertEquals(listOf("node.auth", "node.chat"), result.report.unobservedTargets)
        assertEquals(mapOf("digest-v2" to listOf("node.auth", "node.chat")), result.unobservedByDigest)
        assertEquals(2L, result.matchedSpanCount)
        assertEquals(1L, result.mismatchedDigestSpanCount)
        assertEquals(2L, result.unattributedSpanCount)
        assertEquals(1L, result.outOfWindowSpanCount)
        assertEquals(listOf("digest-v2"), result.deployedDigests)
    }

    @Test
    fun deployedDigestCoverageReportsStalePartialUnavailableAndNoIngressStatesFromServiceSpans() {
        val targets = listOf(CoverageTarget("node.a", deployedDigest = "d1"))
        val span = ServiceSpan(
            traceId = "t1",
            spanId = "s1",
            parentId = "",
            phase = ServiceExecutionPhase.SERVER,
            island = "edge",
            contract = "api",
            operation = "get",
            startedMillis = 50_000L,
            durationMillis = 4.0,
            status = 200,
            node = "node.a",
            graphDigest = "d1",
        )

        val healthy = ObservedCoverage.computeDeployedDigestFromSpans(
            targets = targets,
            spans = listOf(span),
            query = DeployedDigestCoverageQuery(windowEndMillis = 60_000L, nowMillis = 65_000L, horizonMillis = 60_000L),
        )
        assertEquals(DigestCoverageQualification.QUALIFIED, healthy.qualification)
        assertEquals(CoverageStatus.HEALTHY, healthy.report.status)
        assertEquals(1.0, healthy.report.ratio)

        val stale = ObservedCoverage.computeDeployedDigestFromSpans(
            targets = targets,
            spans = listOf(span),
            query = DeployedDigestCoverageQuery(
                windowEndMillis = 60_000L,
                nowMillis = 600_000L,
                horizonMillis = 60_000L,
                staleAfterMillis = 60_000L,
            ),
        )
        assertEquals(DigestCoverageQualification.STALE, stale.qualification)

        val partial = ObservedCoverage.computeDeployedDigestFromSpans(
            targets = targets,
            spans = listOf(span),
            query = DeployedDigestCoverageQuery(
                windowEndMillis = 60_000L,
                nowMillis = 65_000L,
                horizonMillis = 60_000L,
                partial = true,
            ),
        )
        assertEquals(DigestCoverageQualification.PARTIAL, partial.qualification)

        val unavailable = ObservedCoverage.computeDeployedDigestFromSpans(
            targets = targets,
            spans = listOf(span),
            query = DeployedDigestCoverageQuery(windowEndMillis = null, nowMillis = 65_000L),
        )
        assertEquals(DigestCoverageQualification.UNAVAILABLE, unavailable.qualification)
        assertNotNull(unavailable.unavailableReason)

        val noIngress = ObservedCoverage.computeDeployedDigestFromSpans(
            targets = emptyList(),
            spans = listOf(span),
            query = DeployedDigestCoverageQuery(windowEndMillis = 60_000L, nowMillis = 65_000L),
        )
        assertEquals(DigestCoverageQualification.NO_INGRESS, noIngress.qualification)
        assertEquals(CoverageStatus.NO_INGRESS, noIngress.report.status)
    }
}
