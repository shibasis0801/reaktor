package dev.shibasis.reaktor.mcp

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpAppsUiTest {
    private fun makeTool(
        name: String,
        alwaysLoad: Boolean = true,
        ui: McpToolUi? = null,
    ): McpTool = McpTool(
        name = name,
        description = "Tool $name",
        inputSchema = emptyObjectSchema(),
        readOnly = true,
        idempotent = true,
        alwaysLoad = alwaysLoad,
        ui = ui,
    ) { JsonPrimitive("ok") }

    private fun makeResourceServer(): ReaktorMcpServer = ReaktorMcpServer(
        name = "apps-test",
        version = "1.0.0",
        instructions = "Test server",
        tools = emptyList(),
        resources = listOf(
            McpReadResource(
                uri = "ui://example/static-shell",
                name = "Static Shell",
                description = "Static MCP App HTML shell",
                mimeType = MCP_APP_MIME_TYPE,
                read = { "<!doctype html><html><body>static</body></html>" },
            ),
            McpReadResource(
                uri = "ui://example/async-shell",
                name = "Async Shell",
                description = "Suspending MCP App HTML shell",
                mimeType = MCP_APP_MIME_TYPE,
                readSuspending = { "<!doctype html><html><body>async</body></html>" },
            ),
        ),
    )

    @Test
    fun toolsListEmitsExactMetaUiOnlyWhenPresent() {
        val uiSpec = McpToolUi("ui://example/work-desk", setOf("model", "app"))
        val server = ReaktorMcpServer(
            name = "apps-test",
            version = "1.0.0",
            instructions = "Test server",
            tools = listOf(
                makeTool("with_ui", alwaysLoad = false, ui = uiSpec),
                makeTool("without_ui", alwaysLoad = false, ui = null),
                makeTool("default_load_without_ui", alwaysLoad = true, ui = null),
            ),
        )

        val response = server.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""") as JsonObject
        val tools = response["result"]!!.jsonObject["tools"]!!.jsonArray
            .associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }

        val uiObj = tools.getValue("with_ui").jsonObject["_meta"]!!.jsonObject["ui"]!!.jsonObject
        assertEquals("ui://example/work-desk", uiObj["resourceUri"]!!.jsonPrimitive.content)
        assertEquals(listOf("model", "app"), uiObj["visibility"]!!.jsonArray.map { it.jsonPrimitive.content })

        assertNull(tools.getValue("without_ui").jsonObject["_meta"])
        assertNull(tools.getValue("default_load_without_ui").jsonObject["_meta"]!!.jsonObject["ui"])

        assertFailsWith<IllegalArgumentException> { McpToolUi("   ") }
        assertFailsWith<IllegalArgumentException> { McpToolUi("ui://x", emptySet()) }
    }

    @Test
    fun mcpAppHtmlResourceSupportsSyncAndSuspendingRead() = runTest {
        val server = makeResourceServer()
        val list = server.handle("""{"jsonrpc":"2.0","id":2,"method":"resources/list"}""") as JsonObject
        val listed = list["result"]!!.jsonObject["resources"] as JsonArray
        assertEquals(2, listed.size)
        assertTrue(listed.all { it.jsonObject["mimeType"]!!.jsonPrimitive.content == MCP_APP_MIME_TYPE })

        val syncRead = server.handle(
            """{"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"ui://example/static-shell"}}""",
        ) as JsonObject
        val syncEntry = syncRead["result"]!!.jsonObject["contents"]!!.jsonArray.single().jsonObject
        assertEquals(MCP_APP_MIME_TYPE, syncEntry["mimeType"]!!.jsonPrimitive.content)
        assertEquals("<!doctype html><html><body>static</body></html>", syncEntry["text"]!!.jsonPrimitive.content)

        val asyncRead = server.handleSuspending(
            """{"jsonrpc":"2.0","id":4,"method":"resources/read","params":{"uri":"ui://example/async-shell"}}""",
        ) as JsonObject
        val asyncEntry = asyncRead["result"]!!.jsonObject["contents"]!!.jsonArray.single().jsonObject
        assertEquals(MCP_APP_MIME_TYPE, asyncEntry["mimeType"]!!.jsonPrimitive.content)
        assertEquals("<!doctype html><html><body>async</body></html>", asyncEntry["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun batchedResourcesReadRoutesSuspendingResourcesThroughSuspendingReader() = runTest {
        val server = makeResourceServer()
        val batchBody = "[" +
            """{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"ui://example/static-shell"}},""" +
            """{"jsonrpc":"2.0","id":6,"method":"resources/read","params":{"uri":"ui://example/async-shell"}}""" +
            "]"
        val batchRes = server.handleSuspending(batchBody) as JsonArray
        assertEquals(2, batchRes.size)
        val texts = batchRes.map {
            it.jsonObject["result"]!!.jsonObject["contents"]!!.jsonArray.single().jsonObject["text"]!!
                .jsonPrimitive.content
        }
        assertEquals(
            listOf("<!doctype html><html><body>static</body></html>", "<!doctype html><html><body>async</body></html>"),
            texts,
        )
    }
}
