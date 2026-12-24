package dev.shibasis.reaktor.conductor.local.stream

import dev.shibasis.reaktor.conductor.ReasoningFidelity
import dev.shibasis.reaktor.state.assertValid
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SseStreamParserTest {
    @Test
    fun streamLifecycleStateMachineIsValidWithBoundedInFlightExits() {
        val exploration = StreamLifecycle.assertValid()
        assertEquals(
            listOf(StreamLifecycle.connected, StreamLifecycle.finish),
            exploration.shortestPath(StreamPhase.Completed)?.map { it.move },
        )
        assertEquals(
            listOf(StreamLifecycle.connected, StreamLifecycle.toolCallsReady, StreamLifecycle.executeTools),
            exploration.shortestPath(StreamPhase.ExecutingTools)?.map { it.move },
        )
    }

    @Test
    fun sseLineParserDecodesDeltasReasoningToolFragmentsUsageAndDone() {
        assertIs<SseFrame.Ignore>(SseLineParser.parseLine(""))
        assertIs<SseFrame.Ignore>(SseLineParser.parseLine(": keep-alive"))
        assertIs<SseFrame.Ignore>(SseLineParser.parseLine("event: message"))
        assertIs<SseFrame.Done>(SseLineParser.parseLine("data: [DONE]"))
        assertIs<SseFrame.Malformed>(SseLineParser.parseLine("data: {broken"))

        val thinkingFrame = SseLineParser.parseLine(
            """data: {"model":"qwen4","choices":[{"delta":{"reasoning_content":"Check Tabs.kt"}}]}""",
        )
        val thinking = assertIs<SseFrame.Chunk>(thinkingFrame).chunk
        assertEquals("Check Tabs.kt", thinking.reasoningDelta)
        assertEquals(ReasoningFidelity.Thinking, thinking.reasoningFidelity)

        val summaryPayload = """data: {"choices":[{"delta":{"reasoning":"Summary step",""" +
            """"content":"Found it."},"finish_reason":"stop"}],"usage":{"prompt_tokens":120,""" +
            """"completion_tokens":30,"prompt_tokens_details":{"cached_tokens":40},""" +
            """"completion_tokens_details":{"reasoning_tokens":12}}}"""
        val summary = assertIs<SseFrame.Chunk>(SseLineParser.parseLine(summaryPayload)).chunk
        assertEquals("Summary step", summary.reasoningDelta)
        assertEquals(ReasoningFidelity.Summary, summary.reasoningFidelity)
        assertEquals("Found it.", summary.textDelta)
        assertEquals("stop", summary.finishReason)
        assertEquals(StreamUsage(120L, 30L, 40L, 12L), summary.usage)
    }

    @Test
    fun toolCallAssemblerStitchesFragmentedArgumentsParallelCallsAndReusedIndices() {
        val assembler = ToolCallAssembler()
        assembler.accept(
            listOf(
                StreamToolCallDelta(
                    index = 0,
                    id = "call_1",
                    type = "function",
                    name = "read_file",
                    argumentsChunk = "{\"pa",
                ),
                StreamToolCallDelta(
                    index = 1,
                    id = "call_2",
                    type = "function",
                    name = "list",
                    argumentsChunk = "{\"path\":",
                ),
            ),
        )
        assembler.accept(
            listOf(
                StreamToolCallDelta(index = 0, argumentsChunk = "th\":\"src/App.kt\",\"limit\":50}"),
                StreamToolCallDelta(index = 1, argumentsChunk = "\"src\"}"),
            ),
        )
        assembler.accept(
            listOf(
                StreamToolCallDelta(
                    index = 0,
                    id = "call_3",
                    type = "function",
                    name = "search",
                    argumentsChunk = "{\"query\":\"Draft\"}",
                ),
            ),
        )

        assertTrue(assembler.hasCalls())
        val calls = assembler.buildCalls()
        assertEquals(3, calls.size)
        assertEquals("call_1", calls[0].id)
        assertEquals("read_file", calls[0].name)
        assertEquals(JsonPrimitive("src/App.kt"), calls[0].arguments["path"])
        assertNull(calls[0].parseError)

        assertEquals("call_2", calls[1].id)
        assertEquals("list", calls[1].name)
        assertEquals(JsonPrimitive("src"), calls[1].arguments["path"])

        assertEquals("call_3", calls[2].id)
        assertEquals("search", calls[2].name)
        assertEquals(JsonPrimitive("Draft"), calls[2].arguments["query"])

        val serialized = ToolCallAssembler.toAssistantToolCallsJson(calls)
        assertEquals(3, serialized.size)
    }

    @Test
    fun toolCallAssemblerCapturesMalformedArgumentsWithoutCrashing() {
        val assembler = ToolCallAssembler()
        assembler.accept(
            listOf(
                StreamToolCallDelta(index = 0, id = "call_bad", name = "read_file", argumentsChunk = "{\"path\": "),
            ),
        )
        val call = assembler.buildCalls().single()
        assertEquals("call_bad", call.id)
        assertNotNull(call.parseError)
    }
}
