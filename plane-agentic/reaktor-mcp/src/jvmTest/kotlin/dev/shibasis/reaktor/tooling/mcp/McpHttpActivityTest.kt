package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.mcp.MCP_TASKS_VERSION
import dev.shibasis.reaktor.mcp.McpDiscoveryBudget
import dev.shibasis.reaktor.mcp.McpReadResource
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.mcp.emptyObjectSchema
import dev.shibasis.reaktor.tooling.mcp.door.FunctionMcpLink
import dev.shibasis.reaktor.tooling.mcp.door.McpLinkProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class McpHttpActivityTest {
    private val empty = JsonObject(emptyMap())
    private fun session(
        server: ReaktorMcpServer, id: String = "one", form: Boolean = false, version: String? = null,
        progress: (JsonObject) -> Flow<String>? = { null },
    ) = McpHttpSession(id, "test", empty, server, 0, "test", null, System::currentTimeMillis, version, form, progress)

    private fun call(id: Int = 1) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "tools/call")
        putJsonObject("params") {
            put("name", "run")
            putJsonObject("_meta") { put("progressToken", 17) }
        }
    }

    @Test
    fun progressAndCancellationOnlyReachTheOwningSession(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val tool = McpTool("run", "Run", emptyObjectSchema(), true, true) {
            started.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            empty
        }
        val server = ReaktorMcpServer("test", "1", "", listOf(tool))
        val cancel = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "notifications/cancelled")
            putJsonObject("params") { put("requestId", 1) }
        }
        val owner = session(server) { flowOf("Running") }
        val other = session(server, "two")
        try {
            withTimeout(5_000) {
                val event = async(start = CoroutineStart.UNDISPATCHED) { owner.notices().first().jsonObject }
                val pending = owner.exchange(call(), emptyMap())
                started.await()
                val notice = event.await()
                assertEquals(JsonPrimitive("notifications/progress"), notice["method"])
                val params = notice.getValue("params").jsonObject
                assertEquals(JsonPrimitive(17), params["progressToken"])
                assertEquals(JsonPrimitive(1), params["progress"])
                other.exchange(cancel, emptyMap()).await()
                assertFalse(pending.isCompleted)
                owner.exchange(cancel, emptyMap()).await()
                assertNull(pending.await())
            }
        } finally {
            release.countDown()
            owner.close()
            other.close()
        }
    }

    private fun approvalServer(binding: String? = null) = ReaktorMcpServer(
        "test", "1", "", listOf(McpTool("run", "Run", emptyObjectSchema(), false, false) {
            buildJsonObject {
                put("type", "approval-required")
                put("approval", "request")
                put("expiresAtEpochMillis", System.currentTimeMillis() + 60_000)
                binding?.let { put("proofBinding", it) }
            }
        }),
        onInputResponse = { _, _, inputs, state, metadata ->
            buildJsonObject {
                put("inputs", inputs)
                put("state", requireNotNull(state))
                put("transportId", metadata.getValue(McpStreamableHttp.RequestKey))
            }
        },
    )

    @Test
    fun negotiatedFormRequiresAMatchingReplyAndKeepsTheOriginalCall(): Unit = runBlocking {
        val owner = session(approvalServer(), form = true, version = "2025-11-25")
        try {
            withTimeout(5_000) {
                val event = async(start = CoroutineStart.UNDISPATCHED) { owner.notices().first().jsonObject }
                val call = owner.exchange(call(), mapOf("MCP-Protocol-Version" to "2025-11-25"))
                val form = event.await()
                assertEquals(JsonPrimitive("elicitation/create"), form["method"])
                val response = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", form.getValue("id"))
                    putJsonObject("result") { put("action", "decline") }
                }
                owner.exchange(response, emptyMap()).await()
                val result = requireNotNull(call.await()).jsonObject.getValue("result").jsonObject
                assertFalse("resultType" in result)
                val body = result.getValue("structuredContent").jsonObject
                assertEquals(JsonPrimitive("one:" + replayDigest("1")), body["transportId"])
                val input = body.getValue("inputs").jsonObject.getValue("request").jsonObject
                assertEquals(JsonPrimitive(false), input["approved"])
            }
        } finally {
            owner.close()
        }
    }

    @Test
    fun modernInputRequiresPhoneProofAndRetainsCorrelationAcrossRpcIds(): Unit = runBlocking {
        val owner = session(approvalServer("binding"), version = MCP_TASKS_VERSION)
        try {
            val result = requireNotNull(owner.exchange(call(), emptyMap()).await()).jsonObject
                .getValue("result").jsonObject
            assertEquals(JsonPrimitive("input_required"), result["resultType"])
            val input = result.getValue("inputRequests").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("presence"), input["kind"])
            val state = result.getValue("requestState").jsonObject
            assertEquals(JsonPrimitive("binding"), state["proofBinding"])
            val retry = call(2)
            val params = JsonObject(retry.getValue("params").jsonObject + mapOf(
                "inputResponses" to empty, "requestState" to state,
            ))
            val response = owner.exchange(JsonObject(retry + ("params" to params)), emptyMap()).await()
            val body = requireNotNull(response).jsonObject.getValue("result").jsonObject
            assertEquals(state["transportId"], body.getValue("structuredContent").jsonObject["transportId"])
        } finally {
            owner.close()
        }
    }

    @Test
    fun failedAuthorityChecksCanBeRetriedButSettledOrExpiredInputsCannot(): Unit = runBlocking {
        val challenge = McpElicitation(10)
        assertFails { challenge.settle(1, true) { error("Refused") } }
        var decisions = 0
        challenge.settle(2, false) { decisions++ }
        assertFails { challenge.settle(3, true) { decisions++ } }
        assertFails { McpElicitation(2).settle(2, true) { decisions++ } }
        assertEquals(1, decisions)
    }

    @Test
    fun linkedReaderReassemblesBoundedTextBeforeReturningTheResult(): Unit = runBlocking {
        val text = "🌱\n".repeat(300)
        val server = ReaktorMcpServer(
            "test", "1", "", emptyList(),
            resources = listOf(McpReadResource("graph://live", "Graph", "Live") { text }),
            discoveryBudget = McpDiscoveryBudget(resourceBytes = 512),
        )
        for (version in listOf("2025-06-18", "2025-11-25", MCP_TASKS_VERSION)) {
            val link = FunctionMcpLink("test") { server.handle(it) }
            val reader = McpLinkProvider("test", link, protocolVersion = version)
            assertEquals(version, reader.catalog().protocolVersion)
            val result = reader.read("graph://live")
            assertTrue("nextCursor" !in result)
            val content: JsonElement = result.getValue("contents").jsonArray.single()
            assertEquals(text, content.jsonObject.getValue("text").jsonPrimitive.content)
            reader.close()
        }
    }
}
