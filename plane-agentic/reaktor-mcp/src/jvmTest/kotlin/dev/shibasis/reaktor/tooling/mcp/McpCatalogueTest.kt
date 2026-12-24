package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.mcp.McpCatalogue
import dev.shibasis.reaktor.mcp.McpResourceTemplate
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class McpCatalogueTest {
    private val schema = buildJsonObject { put("type", "object") }
    private val server = ReaktorMcpServer("reaktor", "1.0.0", "Use the door.", listOf(
        McpTool("kernel", "Every operation", schema, readOnly = false, idempotent = false, destructive = true, openWorld = true, raw = true,
            title = "Workspace operations", outputSchema = schema) { JsonPrimitive("ran") },
        McpTool("atlas_query", "Answers code questions", schema, readOnly = true, idempotent = true, effect = "read", alwaysLoad = false) { JsonPrimitive("ran") },
        McpTool("quiet", "Carries no metadata", schema, readOnly = true, idempotent = true, alwaysLoad = false) { JsonPrimitive("ran") },
    ), toolsListChanged = true, ttlMs = 5_000, cacheScope = "public", resourceTemplates = listOf(
        McpResourceTemplate("plan://{thread}", "Plan", "A plan"), McpResourceTemplate("answer://{id}/{page}", "Answer", "A paged answer", "text/plain"),
    ))

    @Test fun aSavedCatalogueAnswersTheHandshakeExactlyAsItsServerDid() {
        val directory = Files.createTempDirectory("mcp-catalogue")
        try {
            val file = McpCatalogueFile(directory)
            file.write("bestbuds", McpCatalogue.of(server))
            file.write("bestbuds", McpCatalogue.of(server))
            val standIn = assertNotNull(file.read("bestbuds")).server("reaktor", "1.0.0", "Use the door.", toolsListChanged = true)
            for (method in listOf("initialize", "tools/list", "resources/templates/list", "resources/list", "ping")) {
                assertEquals(answer(server, method), answer(standIn, method), method)
            }
            assertNull(file.read("manna"))
            assertEquals(listOf("bestbuds.json"), Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() })
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun aStandInToolRunsNothingAndSaysSo() {
        val standIn = McpCatalogue.of(server).server("reaktor", "1.0.0", "Use the door.")
        val called = assertNotNull(answer(standIn, "tools/call", buildJsonObject { put("name", "kernel"); putJsonObject("arguments") {} }))
            .jsonObject.getValue("result").jsonObject
        assertEquals(JsonPrimitive(true), called["isError"])
        assertContains(called.toString(), "Nothing ran")
    }

    private fun answer(server: ReaktorMcpServer, method: String, params: JsonObject? = null): JsonElement? = server.handle(buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", method)
        if (method == "initialize") putJsonObject("params") {
            put("protocolVersion", "2025-06-18")
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "test"); put("version", "1") }
        } else params?.let { put("params", it) }
    }.toString())
}
