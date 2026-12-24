package dev.shibasis.reaktor.cloudflare.runtime

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpAppsRuntimeTest {
    private val verifiedAuth = AuthContext(
        principal = PrincipalRef("agent-1", PrincipalKind.AGENT),
        appId = "test-app",
        audience = "test-app",
        tenantId = "tenant-1",
        method = AuthMethod.ACCESS_TOKEN,
    )

    private fun createAppServer(): McpServer {
        val server = McpServer("runtime-apps", "1.0.0")
        server.tool(
            name = "get_plan",
            description = "Read plan",
            schema = { string("plan_id", "Plan ID", required = true) },
            ui = McpToolUi("ui://example/work-desk"),
        ) { mcpText("ok") }
        server.tool(
            name = "plain_tool",
            description = "No UI metadata",
            schema = {},
        ) { mcpText("ok") }
        server.resource(
            uri = "ui://example/work-desk",
            name = "Work Desk",
            description = "Static shell",
            mimeType = MCP_APP_MIME_TYPE,
        ) { "<!doctype html><html><body>shell</body></html>" }
        return server
    }

    @Test
    fun cloudflareMcpEmitsToolMetaUiOnlyWhenConfigured() = runTest {
        val server = createAppServer()
        val listed = Json.parseToJsonElement(
            server.handleRequest("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", auth = verifiedAuth),
        ).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
            .associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }

        val uiMeta = listed.getValue("get_plan").jsonObject["_meta"]!!.jsonObject["ui"]!!.jsonObject
        assertEquals("ui://example/work-desk", uiMeta["resourceUri"]!!.jsonPrimitive.content)
        assertEquals(listOf("model", "app"), uiMeta["visibility"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(listed.getValue("plain_tool").jsonObject["_meta"])
    }

    @Test
    fun cloudflareMcpServesExposureGuardedHtmlAppResource() = runTest {
        val server = createAppServer()
        val resList = Json.parseToJsonElement(
            server.handleRequest("""{"jsonrpc":"2.0","id":2,"method":"resources/list"}""", auth = verifiedAuth),
        ).jsonObject["result"]!!.jsonObject["resources"]!!.jsonArray
        assertEquals(1, resList.size)
        assertEquals(MCP_APP_MIME_TYPE, resList.single().jsonObject["mimeType"]!!.jsonPrimitive.content)

        val read = Json.parseToJsonElement(
            server.handleRequest(
                """{"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"ui://example/work-desk"}}""",
                auth = verifiedAuth,
            ),
        ).jsonObject["result"]!!.jsonObject["contents"]!!.jsonArray.single().jsonObject
        assertEquals(MCP_APP_MIME_TYPE, read["mimeType"]!!.jsonPrimitive.content)
        assertEquals("<!doctype html><html><body>shell</body></html>", read["text"]!!.jsonPrimitive.content)

        val denied = Json.parseToJsonElement(
            server.handleRequest(
                """{"jsonrpc":"2.0","id":4,"method":"resources/read","params":{"uri":"ui://example/work-desk"}}""",
                auth = null,
            ),
        ).jsonObject["result"]!!.jsonObject
        assertTrue(denied["isError"]?.jsonPrimitive?.booleanOrNull == true)
    }
}
