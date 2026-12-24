package dev.shibasis.reaktor.mcp

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.ServiceAccess
import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.PrincipalKind
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.koinApplication

private class Reports : Service("reports") {
    override val access = ServiceAccess(Callers.Holding("reports.read"))
    val hidden by call<Unit, Unit>(effect = Effect.ReadOnly)
    val report by call<Unit, Unit>(effect = Effect.ReadOnly) mcp McpExposure.Read contract OperationMetadata(
        principal = PrincipalKind.Agent,
        permission = "report.detail",
        dataClassification = DataClassification.Sensitive,
    )
}

class McpExposureTest {
    private val service = Reports()
    private val policy = service.mcpPolicy("report", "alpha")
    private val schema = buildJsonObject { put("description", "private-schema") }
    private val grants = setOf("reports.read", "report.detail")
    private val sensitive = setOf(DataClassification.Sensitive)
    private val reader = McpPrincipal(PrincipalKind.Agent, "alpha", grants, sensitive, "agent-a")
    private val denied = listOf(
        McpPrincipal(),
        McpPrincipal(PrincipalKind.Agent, "beta", grants, sensitive),
        McpPrincipal(PrincipalKind.Service, "alpha", grants, sensitive),
        McpPrincipal(PrincipalKind.Agent, "alpha", grants),
        McpPrincipal(PrincipalKind.Agent, "alpha", setOf("report.detail"), sensitive),
        McpPrincipal(PrincipalKind.Agent, "alpha", setOf("reports.read"), sensitive),
    )
    private val call = request("tools/call", buildJsonObject {
        put("name", "report")
        putJsonObject("_meta") {
            put(MCP_META_PRINCIPAL, "Agent")
            put(MCP_META_PERMISSION, "reports.read")
            put("tenantId", "alpha")
            put("approved", true)
        }
    })
    private val list = request("tools/list")

    private fun request(method: String, params: JsonObject = buildJsonObject {}) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", method)
        put("params", params)
    }.toString()

    @Test
    fun serviceServerAndHandoffAgreeOnThePermittedProjection() {
        assertTrue(service.mcpTools.isEmpty())
        var calls = 0
        val report = McpTool("report", "Report", schema, true, true, outputSchema = schema, policy = policy) {
            JsonPrimitive(++calls)
        }
        val hidden = report.copy(name = "hidden", policy = service.mcpPolicy("hidden"))
        fun server(caller: McpPrincipal) =
            ReaktorMcpServer("reports", "1", "", listOf(report, hidden), principal = caller)
        for (caller in denied) {
            val host = server(caller)
            assertTrue(service.mcpTools(caller, "alpha").isEmpty())
            assertTrue(host.toolNames.isEmpty())
            assertFalse("private-schema" in host.handle(list).toString())
            assertTrue("error" in requireNotNull(host.handle(call)).jsonObject)
        }
        assertEquals(0, calls)
        val host = server(reader)
        assertEquals(listOf("report"), service.mcpTools(reader, "alpha").map { it.name })
        assertEquals(listOf("report"), host.toolNames)
        assertTrue("private-schema" in host.handle(list).toString())
        assertTrue("result" in requireNotNull(host.handle(call)).jsonObject)
        assertEquals(1, calls)
        assertTrue(McpCatalogue.of(host).tools.isEmpty())
    }

    @Test
    fun graphAdapterChecksTheSameAccessEvenForDirectExecution() = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(
            dispatcher = StandardTestDispatcher(testScheduler),
            dependencyAdapter = KoinDependencyAdapter(dependencies),
        )
        var calls = 0
        val definition = ToolDefinition("report", "Report", schema, outputSchema = schema, policy = policy)
        val node = ToolNode(graph, listOf(Tool(definition) { ToolResult(JsonPrimitive(++calls)) }))
        graph.attach(node)
        try {
            for (caller in denied + reader) {
                val adapter = McpAdapter(node, "reports", "1", principal = caller)
                val allowed = caller === reader
                assertEquals(allowed, "private-schema" in adapter.handle(list).toString())
                assertEquals(allowed, "result" in requireNotNull(adapter.handle(call)).jsonObject)
                assertEquals(!allowed, adapter.execute("report", buildJsonObject {}).isError)
                adapter.close()
            }
            assertEquals(2, calls)
        } finally {
            graph.close()
            dependencies.close()
        }
    }

    @Test
    fun approvalIsCheckedOnlyAfterAccessAndConsumedForOneExactCall() {
        var checks = 0
        var calls = 0
        val guarded = policy.copy(
            exposure = McpExposure.Confirm,
            metadata = policy.metadata.copy(confirmation = ConfirmationMode.Presence),
        )
        val tool = McpTool("report", "Report", schema, false, false, policy = guarded) { JsonPrimitive(++calls) }
        val verify = McpConfirmation { caller, name, mode, arguments ->
            checks++
            caller === reader && name == "report" && mode == ConfirmationMode.Presence &&
                arguments.isEmpty() && checks == 1
        }
        fun server(caller: McpPrincipal) = ReaktorMcpServer(
            "reports", "1", "", listOf(tool), principal = caller, confirmation = verify,
        )
        denied.forEach { server(it).handle(call) }
        val host = server(reader)
        host.handle(request("tools/call", buildJsonObject {
            put("name", "report")
            putJsonObject("arguments") { put("tenantId", "beta") }
        }))
        assertEquals(0, checks)
        host.handle(call)
        assertEquals(1, calls)
        assertTrue("confirmation required" in host.handle(call).toString())
        assertEquals(2, checks)
        assertEquals(1, calls)
    }

    @Test
    fun authenticatedListingsAndReadsStayPrivateAndCannotBeRestoredByAnAnonymousHost() {
        val resource = McpReadResource("doc://1", "Document", "Report", cacheScope = "public", policy = policy) {
            "document-content"
        }
        val server = ReaktorMcpServer(
            "reports", "1", "", emptyList(), resources = listOf(resource), cacheScope = "public", principal = reader,
            resourceTemplates = listOf(McpResourceTemplate("doc://{id}", "Document", "Report", policy = policy)),
            prompts = listOf(McpPrompt("summary", "Summarize", policy = policy) { "summary" }),
        )
        val params = buildJsonObject { put("uri", resource.uri) }
        val listing = requireNotNull(server.handle(request("resources/list"))).jsonObject.getValue("result")
        val answer = requireNotNull(server.handle(request("resources/read", params))).jsonObject.getValue("result")
        assertEquals(JsonPrimitive("private"), listing.jsonObject["cacheScope"])
        assertEquals(JsonPrimitive("private"), answer.jsonObject["cacheScope"])
        assertTrue("document-content" in answer.toString())
        assertTrue("result" in requireNotNull(server.handle(request("resources/subscribe", params))).jsonObject)
        assertEquals(1, server.notifyResourceUpdated(resource.uri).size)
        val saved = McpCatalogue.of(server)
        assertTrue(saved.prompts.isEmpty())
        assertTrue(saved.resourceTemplates.isEmpty())
    }

    @Test
    fun templatesReadsAndBothSubscriptionFormsRespectSubjectAndTenant() {
        var reads = 0
        val restricted = policy.copy(subject = "agent-b")
        val resource = McpReadResource("doc://1", "private-doc", "Report", policy = restricted) {
            reads++
            "restricted"
        }
        val template = McpResourceTemplate("doc://{id}", "private-doc", "Report", policy = restricted)
        val server = ReaktorMcpServer(
            "reports", "1", "", emptyList(), resourceTemplates = listOf(template), principal = reader,
            resourceList = { listOf(resource) }, resourceRead = { _, _ -> resource },
        ).withResources(listOf(resource.copy(uri = "static://1")))
        for (method in listOf("resources/list", "resources/templates/list")) {
            assertFalse("private-doc" in server.handle(request(method)).toString())
        }
        for (uri in listOf("doc://1", "static://1")) {
            val params = buildJsonObject { put("uri", uri) }
            for (method in listOf("resources/read", "resources/subscribe")) {
                assertTrue("error" in requireNotNull(server.handle(request(method, params))).jsonObject)
            }
        }
        server.handle(request("subscriptions/listen", buildJsonObject { put("resourceSubscriptions", true) }))
        assertTrue(server.notifyResourceUpdated("doc://1").isEmpty())
        assertTrue(server.notifyResourceUpdated("static://1").isEmpty())
        assertEquals(0, reads)
    }
}
