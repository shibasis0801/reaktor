package dev.shibasis.reaktor.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class SuspendingMcpDispatchTest {
    private fun toolCallBody(name: String, metaValue: String? = null): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "tools/call")
        putJsonObject("params") {
            put("name", name)
            putJsonObject("arguments") { put("input", "hello") }
            if (metaValue != null) {
                putJsonObject("_meta") { put("caller", metaValue) }
            }
        }
    }.toString()

    @Test
    fun handleSuspendingDispatchesExecuteSuspendingWithoutBlockingFallback() = runTest {
        var syncCalls = 0
        var suspendCalls = 0
        val tool = McpTool(
            name = "async_echo",
            description = "Suspending echo tool",
            inputSchema = objectSchema(mapOf("input" to stringSchema("Input"))),
            readOnly = true,
            idempotent = true,
            executeSuspending = { args ->
                suspendCalls++
                delay(1)
                buildJsonObject { put("echo", args.getValue("input")) }
            },
        ) {
            syncCalls++
            error("Sync fallback must not be called on handleSuspending")
        }
        val server = ReaktorMcpServer("test", "1", "test", listOf(tool))
        val connection = server.openConnection {}
        try {
            val reply = assertNotNull(connection.handleSuspending(toolCallBody("async_echo"))).jsonObject
            val structured = reply.getValue("result").jsonObject.getValue("structuredContent").jsonObject
            assertEquals("hello", structured["echo"]?.jsonPrimitive?.contentOrNull)
            assertEquals(1, suspendCalls)
            assertEquals(0, syncCalls)
        } finally {
            connection.close()
        }
    }

    @Test
    fun handleSuspendingDispatchesExecuteWithMetaSuspendingAndPropagatesCancellation() = runTest {
        var syncCalls = 0
        val metaTool = McpTool(
            name = "meta_echo",
            description = "Meta-aware suspending tool",
            inputSchema = objectSchema(mapOf("input" to stringSchema("Input"))),
            readOnly = true,
            idempotent = true,
            executeWithMetaSuspending = { args, meta ->
                delay(1)
                buildJsonObject {
                    put("input", args.getValue("input"))
                    put("caller", meta["caller"] ?: JsonPrimitive("none"))
                }
            },
        ) {
            syncCalls++
            error("Sync fallback must not be called")
        }
        val cancellingTool = suspendingMcpTool(
            name = "cancel_me",
            description = "Cancels coroutine",
            inputSchema = objectSchema(mapOf("input" to stringSchema("Input"))),
            readOnly = true,
            idempotent = true,
        ) {
            throw CancellationException("client aborted")
        }
        val server = ReaktorMcpServer("test", "1", "test", listOf(metaTool, cancellingTool))

        val metaReply = assertNotNull(server.handleSuspending(toolCallBody("meta_echo", metaValue = "agent-1"))).jsonObject
        val structured = metaReply.getValue("result").jsonObject.getValue("structuredContent").jsonObject
        assertEquals("agent-1", structured["caller"]?.jsonPrimitive?.contentOrNull)
        assertEquals(0, syncCalls)

        assertFailsWith<CancellationException> {
            server.handleSuspending(toolCallBody("cancel_me"))
        }
    }
}
