package dev.shibasis.reaktor.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class McpDiscoveryTest {
    private val budget = McpDiscoveryBudget(pageItems = 2, pageBytes = 1024, descriptionBytes = 32, resourceBytes = 512)
    private val names = listOf("gamma", "alpha", "beta", "delta", "epsilon")
    private val prose = "💡".repeat(100)
    private val tools = names.map { McpTool(it, prose, emptyObjectSchema(), true, true) { JsonNull } }
    private val server = ReaktorMcpServer(
        "test", "1", "", tools,
        prompts = names.map { McpPrompt(it, prose) { "rendered" } },
        resources = names.map { McpReadResource("graph://$it", it, prose) { it } },
        resourceTemplates = names.map { McpResourceTemplate("graph://$it/{id}", it, prose) },
        discoveryBudget = budget,
    )

    private fun request(method: String, params: JsonObject) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", method)
        put("params", params)
    }.toString()

    private fun ask(
        method: String, params: JsonObject = JsonObject(emptyMap()), host: McpMessageHandler = server,
    ) = requireNotNull(host.handle(request(method, params))).jsonObject

    @Test
    fun allListsRespectCountAndUtf8LimitsWithoutReorderingOrLosingDescriptors() {
        val methods = mapOf(
            "tools/list" to "tools", "resources/list" to "resources",
            "resources/templates/list" to "resourceTemplates", "prompts/list" to "prompts",
        )
        for ((method, field) in methods) {
            val seen = mutableListOf<String>()
            var cursor: JsonElement? = null
            do {
                val page = ask(method, buildJsonObject {
                    cursor?.let { put("cursor", it) }
                    put("limit", 999)
                }).getValue("result").jsonObject
                assertEquals(JsonPrimitive(MCP_DESCRIPTOR_VERSION), page["descriptorVersion"])
                assertTrue(page.toString().encodeToByteArray().size <= budget.pageBytes)
                val rows = page.getValue(field).jsonArray
                assertTrue(rows.size in 1..2)
                for (item in rows) {
                    val text = item.jsonObject.getValue("description").jsonPrimitive.content
                    assertTrue(text.endsWith("…") && text.encodeToByteArray().size <= budget.descriptionBytes)
                    seen += item.jsonObject.getValue("name").jsonPrimitive.content
                }
                assertTrue(seen.size <= names.size)
                cursor = page["nextCursor"]
            } while (cursor != null)
            assertEquals(names, seen)
        }
    }

    @Test
    fun handoffRetainsAllStaticPagesAndNeverCachesResourceMembership() {
        val catalogue = McpCatalogue.of(server)
        val json = Json { encodeDefaults = true }
        val saved = json.encodeToString(McpCatalogue.serializer(), catalogue)
        val restored = json.decodeFromString(McpCatalogue.serializer(), saved)
        assertEquals(names.size, restored.tools.size)
        assertEquals(names.size, restored.prompts.size)
        assertFails { restored.copy(descriptorVersion = "future") }
        val host = restored.server("test", "1", "")
        val cursor = ask("tools/list").getValue("result").jsonObject.getValue("nextCursor")
        val params = buildJsonObject { put("cursor", cursor) }
        assertEquals(ask("tools/list", params), ask("tools/list", params, host))
        assertTrue("error" in ask("prompts/list", params))
        val resources = ask("resources/list", host = host).getValue("result").jsonObject
        assertTrue(resources.getValue("resources").jsonArray.isEmpty())
    }

    @Test
    fun staleCursorsAndOversizedSchemasFailClosed() {
        val cursor = ask("tools/list").getValue("result").jsonObject.getValue("nextCursor")
        val changed = ReaktorMcpServer("test", "1", "", tools.reversed())
        assertTrue("error" in ask("tools/list", buildJsonObject { put("cursor", cursor) }, changed))
        assertTrue("error" in ask("tools/list", buildJsonObject { put("limit", 0) }))
        val schema = buildJsonObject { put("description", "x".repeat(1024)) }
        val large = ReaktorMcpServer("test", "1", "", listOf(tools.first().copy(inputSchema = schema)),
            discoveryBudget = budget)
        assertTrue("error" in ask("tools/list", host = large))
        assertEquals(32, boundMcpText("x".repeat(100), 32, "y".repeat(200)).length)
    }

    @Test
    fun resourcePagesPreserveEscapesAndSurrogatesAndRecheckTheProjection() {
        var body = "🌱\n\t\"\\".repeat(300)
        val uri = "graph://live"
        val host = ReaktorMcpServer("test", "1", "", emptyList(), resourceRead = { requested, meta ->
            if (requested != uri || meta["view"] != JsonPrimitive("mine")) null
            else McpReadResource(uri, "Graph", "Live", ttlMs = 0) { body }
        }, discoveryBudget = budget)
        fun read(cursor: JsonElement?, view: String = "mine") = ask("resources/read", buildJsonObject {
            put("uri", uri)
            putJsonObject("_meta") { put("view", view) }
            cursor?.let { put("cursor", it) }
        }, host)
        val first = read(null).getValue("result").jsonObject.getValue("nextCursor")
        assertTrue("error" in read(first, "another"))
        val restored = StringBuilder()
        var cursor: JsonElement? = null
        do {
            val result = read(cursor).getValue("result").jsonObject
            assertTrue(result.toString().encodeToByteArray().size <= budget.resourceBytes)
            val part = result.getValue("contents").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            assertFalse(part.first().isLowSurrogate() || part.last().isHighSurrogate())
            restored.append(part)
            assertTrue(restored.length <= body.length)
            cursor = result["nextCursor"]
        } while (cursor != null)
        assertEquals(body, restored.toString())
        body += "changed"
        assertTrue("error" in read(first))
    }

    @Test
    fun legacyAndModernSessionsSharePagingButNegotiateDifferentMethods() {
        for (version in REAKTOR_MCP_PROTOCOL_VERSIONS) {
            val modern = version == MCP_TASKS_VERSION
            val params = buildJsonObject { putJsonObject("_meta") { put(MCP_REQUEST_VERSION, version) } }
            val tools = ask("tools/list", params).getValue("result").jsonObject
            assertEquals(modern, "resultType" in tools)
            assertTrue(tools.toString().encodeToByteArray().size <= budget.pageBytes)
            assertEquals(modern, "error" in ask("ping", params))
            assertTrue("nextCursor" in tools)
            assertTrue("error" in ask("tasks/list", params))
            if (!modern) {
                val greeting = ask("initialize", buildJsonObject { put("protocolVersion", version) })
                assertEquals(JsonPrimitive(version), greeting.getValue("result").jsonObject["protocolVersion"])
            }
        }
        val details = ask("server/discover").getValue("result").jsonObject.getValue("_meta").jsonObject
        assertEquals(budget.describe(), details[MCP_DISCOVERY])
        val bad = ask("tools/list", buildJsonObject { putJsonObject("_meta") { put(MCP_REQUEST_VERSION, "new") } })
        assertEquals(JsonPrimitive(MCP_ERROR_UNSUPPORTED_VERSION), bad.getValue("error").jsonObject["code"])
    }

    @Test
    fun onlyModernRequestsCanControlTasksAndSubmitInput() {
        var resumed = 0
        val tasks = object : McpTasks {
            override fun call(tool: String, arguments: JsonObject, metadata: JsonObject): JsonObject? = null
            override fun request(method: String, params: JsonObject) = buildJsonObject { put("method", method) }
        }
        val host = ReaktorMcpServer(
            "test", "1", "", tools, tasks = tasks,
            onInputResponse = { _, _, _, _, _ -> resumed++; JsonObject(emptyMap()) },
        )
        for (version in REAKTOR_MCP_PROTOCOL_VERSIONS) {
            val params = buildJsonObject {
                put("name", names.first())
                put("taskId", "one")
                putJsonObject("inputResponses") {}
                putJsonObject("_meta") { put(MCP_REQUEST_VERSION, version) }
            }
            for (method in listOf("tasks/get", "tasks/update", "tasks/cancel", "tools/call")) {
                assertEquals(version == MCP_TASKS_VERSION, "result" in ask(method, params, host))
            }
        }
        assertEquals(1, resumed)
    }

    @Test
    fun asynchronousProjectionCannotReuseACursorAfterVisibilityChanges() = runTest {
        val definitions = names.map { ToolDefinition(it, prose) }
        suspend fun list(visible: List<ToolDefinition>, cursor: JsonElement? = null) = requireNotNull(
            server.handleAsync(request("tools/list", buildJsonObject { cursor?.let { put("cursor", it) } }), visible) {
                _, _ -> error("A list must not execute a tool")
            },
        ).jsonObject
        val cursor = list(definitions).getValue("result").jsonObject.getValue("nextCursor")
        assertTrue("error" in list(definitions.drop(1), cursor))
    }

    @Test
    fun resourceSubscriptionsAreIdempotentAndConnectionScoped() {
        val events = mutableListOf<JsonElement>()
        val observer = server.openConnection { events += it }
        val other = server.openConnection { error("Wrong subscriber") }
        val uri = "graph://alpha"
        val params = buildJsonObject { put("uri", uri) }
        repeat(2) { ask("resources/subscribe", params, observer) }
        assertEquals(1, server.notifyResourceUpdated(uri).size)
        assertEquals(JsonPrimitive("notifications/resources/updated"), events.single().jsonObject["method"])
        ask("resources/unsubscribe", params, observer)
        assertTrue(server.notifyResourceUpdated(uri).isEmpty())
        ask("resources/subscribe", params, other)
        other.close()
        observer.close()
        assertTrue(server.connectionSubscriptions().isEmpty())
    }
}
