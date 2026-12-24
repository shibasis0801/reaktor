package dev.shibasis.reaktor.cloudflare.runtime

import dev.shibasis.reaktor.cloudflare.Hono
import dev.shibasis.reaktor.cloudflare.security.RouteGate
import dev.shibasis.reaktor.cloudflare.security.served
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class McpSecurityTest {
    @Test
    fun rejectsNonObjectJsonRpcPayloadsWithInvalidRequestCode() = runTest {
        val server = McpServer("test-mcp", "1.0.0")
        for (payload in listOf("null", "123", "\"hello\"", "[]", "[1]")) {
            val response = server.handleRequest(payload)
            val parsed = Json.parseToJsonElement(response)
            val errorObj = if (parsed is kotlinx.serialization.json.JsonArray) {
                parsed.first().jsonObject["error"]!!.jsonObject
            } else {
                parsed.jsonObject["error"]!!.jsonObject
            }
            assertEquals(-32600, errorObj["code"]!!.jsonPrimitive.int, "Expected -32600 for payload $payload")
        }
    }

    @Test
    fun mountsMcpRoutesWithExplicitRouteGate() {
        val app = Hono()
        val server = McpServer("test-mcp", "1.0.0")
        val gate = RouteGate.Caller(
            rule = "mcp.caller",
            authenticate = { _, _ -> null },
            admits = { true },
        )
        app.mcp("/mcp", server, gate = gate, allowedOrigins = setOf("https://app.example"))
        val served = app.served()
        assertTrue(served.any { it.method == "POST" && it.path == "/mcp" && it.gate == "mcp.caller" && !it.public })
        assertTrue(served.any { it.method == "GET" && it.path == "/mcp" && it.gate == "mcp.caller" && !it.public })
    }
}
