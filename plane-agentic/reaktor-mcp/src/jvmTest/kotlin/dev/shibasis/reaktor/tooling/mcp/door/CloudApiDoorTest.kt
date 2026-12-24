package dev.shibasis.reaktor.tooling.mcp.door

import com.sun.net.httpserver.HttpServer
import dev.shibasis.reaktor.cloud.api.CloudApis
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.operation.Access
import dev.shibasis.reaktor.tooling.operation.CloudApiTools
import dev.shibasis.reaktor.tooling.operation.Invocation
import dev.shibasis.reaktor.tooling.operation.OperationAuthority
import dev.shibasis.reaktor.tooling.operation.OperationId
import dev.shibasis.reaktor.tooling.operation.OperationKernel
import dev.shibasis.reaktor.tooling.operation.OperationNode
import dev.shibasis.reaktor.tooling.operation.Outcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.koinApplication
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CloudApiDoorTest {
    private val directory = Files.createTempDirectory("cloud-door")
    private val dependencies = koinApplication {}
    private val graph = Graph(dependencyAdapter = KoinDependencyAdapter(dependencies))
    private val approvals = TestDoorApprovals()
    private lateinit var server: HttpServer
    private val hits = mutableListOf<String>()
    private lateinit var kernel: OperationKernel

    @BeforeTest fun cloudflare() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v4/accounts/acct/workers/scripts") { exchange ->
            hits += "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.requestHeaders.getFirst("Authorization")}"
            val bytes = """{"success":true,"result":[{"id":"bot-service"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v4/accounts/acct/d1/database") { exchange ->
            hits += "${exchange.requestMethod} ${exchange.requestURI.path}"
            val bytes = """{"success":true,"result":[]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v4/accounts/acct/workers/domains") { exchange ->
            hits += "${exchange.requestMethod} ${exchange.requestURI.path}"
            val bytes = """{"success":false,"errors":[{"code":10000,"message":"Authentication error"}]}""".toByteArray()
            exchange.sendResponseHeaders(403, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val spec = """
            {"openapi":"3.0.3","info":{"title":"Cloudflare API","version":"4"},"servers":[{"url":"http://127.0.0.1:${server.address.port}/v4"}],
             "paths":{"/accounts/{account_id}/workers/scripts":{"parameters":[{"name":"account_id","in":"path","required":true,"schema":{"type":"string"}}],
               "get":{"operationId":"worker-script-list-workers","summary":"List Workers"}},
              "/accounts/{account_id}/workers/domains":{"parameters":[{"name":"account_id","in":"path","required":true,"schema":{"type":"string"}}],
               "get":{"operationId":"worker-domain-list-domains","summary":"List Domains","x-api-token-group":["Workers Scripts Read","Workers Scripts Write"]}},
              "/accounts/{account_id}/workers/scripts/{script_name}":{"parameters":[{"name":"account_id","in":"path","required":true,"schema":{"type":"string"}},
                {"name":"script_name","in":"path","required":true,"schema":{"type":"string"}}],
               "put":{"operationId":"worker-script-upload-worker-module","summary":"Upload Worker Module"},
               "delete":{"operationId":"worker-script-delete-worker","summary":"Delete Worker"}},
              "/accounts/{account_id}/d1/database/{database_id}/query":{"parameters":[{"name":"account_id","in":"path","required":true,"schema":{"type":"string"}},
                {"name":"database_id","in":"path","required":true,"schema":{"type":"string"}}],
               "post":{"operationId":"cloudflare-d1-query-database","summary":"Query D1 Database"}}}}
        """.trimIndent()
        val workspace = directory.resolve("workspace").toFile().apply { File(this, "config/mcp").mkdirs() }
        File(workspace, "config/mcp/cloudflare.token").writeText("fixture-token\n")
        val apis = CloudApis(workspace, home = directory.resolve("home").toFile(), sources = mapOf("cloudflare" to "fixture"), fetch = { spec })
        graph.attach(OperationNode(graph, "cloud", CloudApiTools.operations(apis)))
        kernel = OperationKernel(graph, OperationAuthority(policy = DoorPolicy.Guarded, approvals = approvals,
            log = CallLog(directory.resolve("calls.jsonl"), CallCaller("codex"))))
        val catalog = kernel.catalog().filter { it.provider == "cloud" }
        assertEquals(7, catalog.size)
        assertEquals(SafetyClass.ProductionReversibleWrite, catalog.single { it.id.value == "cloud.api.write" }.effect)
        assertEquals(SafetyClass.Destructive, catalog.single { it.id.value == "cloud.api.delete" }.effect)
    }

    @AfterTest fun stop() {
        server.stop(0)
        graph.close()
        dependencies.close()
        directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
    }

    @Test fun anAgentFindsAnyOperationReadsFreelyAndWaitsForAPersonToChangeAnything() = runBlocking {
        val found = call("cloud.api.search", buildJsonObject { put("query", "list workers"); put("api", "cloudflare") }).text()
        assertTrue("cloudflare:worker-script-list-workers" in found, found)

        val read = call("cloud.api.read", buildJsonObject {
            put("operation", "cloudflare:worker-script-list-workers")
            putJsonObject("arguments") { put("account_id", "acct") }
        }).text()
        assertTrue("bot-service" in read, read)
        assertEquals(listOf("GET /v4/accounts/acct/workers/scripts Bearer fixture-token"), hits)

        val upload = buildJsonObject {
            put("operation", "cloudflare:worker-script-upload-worker-module")
            putJsonObject("arguments") { put("account_id", "acct"); put("script_name", "bot-service"); putJsonObject("body") { put("main_module", "index.js") } }
        }
        val unplanned = Invocation(OperationId("cloud.api.write"), upload, CallCaller("codex"), "fixture-unplanned")
        approvals.decide(assertIs<Outcome.ApprovalRequired>(kernel.invoke(unplanned)).approval, approve = true, by = "fixture-person")
        assertTrue("Plan it with cloud.api.plan" in kernel.invoke(unplanned).text())
        val plan = assertIs<Outcome.Completed>(call("cloud.api.plan", upload)).result.jsonObject
        assertEquals("main_module", plan.getValue("changes").jsonArray.single().jsonObject.getValue("after").jsonObject.keys.single())
        val planned = JsonObject(upload + ("arguments" to JsonObject(upload.getValue("arguments").jsonObject + ("plan" to plan.getValue("digest")))))
        val request = Invocation(OperationId("cloud.api.write"), planned, CallCaller("codex"), "fixture-upload")
        val held = assertIs<Outcome.ApprovalRequired>(kernel.invoke(request))
        assertEquals(1, hits.size, "nothing changes on Cloudflare before a person approves")

        val misfiled = call("cloud.api.read", upload).text()
        assertTrue("causes ProductionReversibleWrite" in misfiled, misfiled)
        assertEquals(1, hits.size)
        approvals.decide(held.approval, approve = true, by = "fixture-person")
        assertIs<Outcome.Completed>(kernel.invoke(request))
        assertIs<Outcome.Completed>(kernel.invoke(request))
        assertEquals(2, hits.size, "the approved provider write executes once")
        assertTrue(hits.last().startsWith("PUT "))
    }

    @Test fun fullAccessReadsAndWritesFreelyButAProductionDeleteOrSqlWaitsForHardwarePresence() = runBlocking {
        val trusted = mutableSetOf<CallerProof>()
        val authority = OperationAuthority(
            DoorPolicy(),
            TestDoorApprovals(),
            presenceVerifier = PresenceVerifier { proof, _ -> trusted.remove(proof) },
        )
        val fullAccess = OperationKernel(graph, authority)
        suspend fun call(name: String, arguments: JsonObject, requestId: String? = null) =
            fullAccess.invoke(Invocation(OperationId(name), arguments, CallCaller("codex"), requestId))
        suspend fun planned(operation: String, arguments: JsonObject): JsonObject {
            val request = buildJsonObject {
                put("operation", operation)
                put("arguments", arguments)
            }
            val plan = assertIs<Outcome.Completed>(call("cloud.api.plan", request)).result.jsonObject.getValue("digest")
            val withPlan = request.getValue("arguments").jsonObject + ("plan" to plan)
            return JsonObject(request + ("arguments" to JsonObject(withPlan)))
        }
        val read = buildJsonObject {
            put("operation", "cloudflare:worker-script-list-workers")
            putJsonObject("arguments") { put("account_id", "acct") }
        }
        assertIs<Outcome.Completed>(call("cloud.api.read", read))
        val script = buildJsonObject {
            put("account_id", "acct")
            put("script_name", "bot-service")
        }
        val module = buildJsonObject { put("main_module", "index.js") }
        val upload = planned("cloudflare:worker-script-upload-worker-module", JsonObject(script + ("body" to module)))
        assertIs<Outcome.Completed>(call("cloud.api.write", upload, "full-access-upload"))
        assertEquals(listOf("GET", "PUT"), hits.map { it.substringBefore(' ') })

        val delete = planned("cloudflare:worker-script-delete-worker", script)
        val held = assertIs<Outcome.ApprovalRequired>(call("cloud.api.delete", delete, "full-access-delete"))
        val binding = assertNotNull(held.proofBinding)
        assertEquals(SafetyClass.Destructive, held.effect)
        val query = buildJsonObject {
            put("account_id", "acct")
            put("database_id", "prod-db")
            putJsonObject("body") { put("sql", "delete from buds") }
        }
        val sql = planned("cloudflare:cloudflare-d1-query-database", query)
        assertNotNull(assertIs<Outcome.ApprovalRequired>(call("cloud.api.write", sql, "full-access-sql")).proofBinding)
        assertEquals(2, hits.size, "nothing is deleted or queried before verified presence")

        val attestation = PresenceAttestation("owner", "device-key", binding, "nonce", "signature", 10)
        val presence = CallerProof.DesktopTouchId(attestation)
        trusted += presence
        val invocation = Invocation(OperationId("cloud.api.delete"), delete, CallCaller("codex"), "full-access-delete")
        assertIs<Outcome.Completed>(fullAccess.invokeWithProof(invocation, presence))
        assertTrue(hits.last().startsWith("DELETE /v4/accounts/acct/workers/scripts/bot-service"), hits.last())
        val deleteEntry = fullAccess.access(listOf("codex")).single { it.id.value == "cloud.api.delete" }
        assertEquals(Access.Ask, deleteEntry.seats["codex"])
    }

    @Test fun aRefusedReadSaysWhichSignInWasUsedAndWhatTheOperationNeeds() = runBlocking {
        val refused = call("cloud.api.read", buildJsonObject {
            put("operation", "cloudflare:worker-domain-list-domains")
            putJsonObject("arguments") { put("account_id", "acct") }
        }).text()
        assertTrue("config/mcp/cloudflare.token" in refused && "Workers Scripts Read, Workers Scripts Write" in refused, refused)
    }

    private suspend fun call(name: String, arguments: JsonObject): Outcome =
        kernel.invoke(Invocation(OperationId(name), arguments, CallCaller("codex")))

    private fun Outcome.text(): String = when (this) {
        is Outcome.Completed -> result.toString()
        is Outcome.Failed -> message
        else -> error("Unexpected outcome $this")
    }
}
