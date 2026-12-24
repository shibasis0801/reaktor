package dev.shibasis.reaktor.cloud.grafana

import dev.shibasis.reaktor.cloud.api.CloudDeclarations
import dev.shibasis.reaktor.cloud.api.GrafanaWake
import dev.shibasis.reaktor.cloud.api.PlannedRequest
import dev.shibasis.reaktor.cloud.api.WritePlans
import dev.shibasis.reaktor.cloud.http.ConfigInputException
import dev.shibasis.reaktor.cloud.http.Credentials
import dev.shibasis.reaktor.cloud.withConfigCheckout
import kotlin.test.assertNotNull
import dev.shibasis.reaktor.cloud.api.FieldChange
import dev.shibasis.reaktor.cloud.api.GrafanaSite
import dev.shibasis.reaktor.cloud.http.CredentialName
import dev.shibasis.reaktor.cloud.http.InvalidHeaderValue
import dev.shibasis.reaktor.cloud.http.MissingCredential
import dev.shibasis.dependeasy.files.deleteTreeSafely
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GrafanaClientTest {
    @Test fun authAndWakeSelectTheirSourcesIndependently() = withConfigCheckout { checkout ->
        val root = checkout.workspace
        checkout.put(root, "config/telemetry.prod.json", """{TEST_AUTH:"old-api",TEST_WAKE:"old-wake"}""")
        val shared = checkout.put(checkout.root, Credentials.SharedTelemetry, """{"TEST_AUTH":"new-api","TEST_WAKE":"new-wake"}""")
        checkout.put(checkout.root, CloudDeclarations.SharedPath, """{
            "grafana":{"url":"https://grafana.example","token":{"file":"config/telemetry/telemetry.prod.json","key":"TEST_AUTH"},
            "wake":{"path":"/wake","token":{"file":"config/telemetry/telemetry.prod.json","key":"TEST_WAKE"}}}
        }""")
        val site = assertNotNull(CloudDeclarations.of(root).grafana)
        val token = assertNotNull(site.token)
        val wake = assertNotNull(site.wake).token
        var environment = mapOf(token.key to "synthetic-env")
        val credentials = Credentials(root, { environment[it] })
        val https = "https://GRAFANA.example:443/api/health"
        assertEquals(token.key, credentials.resolveGrafana(token, https).source)
        assertEquals(shared.path, credentials.resolveGrafana(wake, https).source)
        environment = mapOf(wake.key to "synthetic-env")
        assertEquals(shared.path, credentials.resolveGrafana(token, https).source)
        assertEquals(wake.key, credentials.resolveGrafana(wake, https).source)
        shared.writeText("""{"TEST_AUTH":false,"TEST_WAKE":"new-wake"}""")
        assertEquals(shared.toPath(), assertFailsWith<ConfigInputException> { credentials.resolveGrafana(token, https) }.path)
        shared.writeText("""{"TEST_AUTH":"bad\r\nheader","TEST_WAKE":"new-wake"}""")
        val rejected = assertFailsWith<InvalidHeaderValue> { credentials.resolveGrafana(token, https).header(token.key) }
        assertEquals("Invalid HTTP header value at ${shared.path} (TEST_AUTH)", rejected.message)
        assertEquals(null, rejected.cause)
        assertTrue(shared.delete())
        environment = emptyMap()
        for (entry in listOf(token, wake)) {
            assertFailsWith<MissingCredential> { credentials.resolveGrafana(entry, https) }
        }
    }

    @Test fun overrideNeedsItsOwnAuthAndWakeCredentials(): Unit = withConfigCheckout { checkout ->
        val local = checkout.put(checkout.workspace, "config/local.json", """{TEST_AUTH:"local-api",TEST_WAKE:"local-wake"}""")
        checkout.put(checkout.root, Credentials.SharedTelemetry, """{"TEST_AUTH":"new-api","TEST_WAKE":"new-wake"}""")
        checkout.put(checkout.root, CloudDeclarations.SharedPath, """{
            "grafana":{"url":"https://grafana.example","token":{"file":"config/telemetry/telemetry.prod.json","key":"TEST_AUTH"},
            "wake":{"path":"/wake","token":{"file":"config/telemetry/telemetry.prod.json","key":"TEST_WAKE"}}}
        }""")
        val defaults = assertNotNull(CloudDeclarations.of(checkout.workspace).grafana)
        checkout.put(checkout.workspace, CloudDeclarations.OverridePath, """{
            "grafana":{"url":"https://override.example","token":{"file":"config/local.json","key":"TEST_AUTH"},
            "wake":{"path":"/wake","token":{"file":"config/local.json","key":"TEST_WAKE"}}}
        }""")
        val override = assertNotNull(CloudDeclarations.of(checkout.workspace).grafana)
        val credentials = Credentials(checkout.workspace) { error("The override must not consult ambient credentials") }
        val token = assertNotNull(override.token)
        assertEquals(local.path, credentials.resolveGrafana(token, override.url).source)
        assertEquals(local.path, credentials.resolveGrafana(assertNotNull(override.wake).token, override.url).source)
        local.writeText("export TEST_AUTH='local-api'\nTEST_WAKE=local-wake\n")
        assertEquals(local.path, credentials.resolveGrafana(token, override.url).source)
        for (destination in listOf(override.url, "http://grafana.example", "https://grafana.example:444")) {
            assertFailsWith<MissingCredential> { credentials.resolveGrafana(assertNotNull(defaults.token), destination) }
        }
        assertTrue(local.delete())
        assertFailsWith<MissingCredential> { credentials.resolveGrafana(token, override.url) }
        val workspaceCopy = checkout.put(checkout.workspace, Credentials.SharedTelemetry, """{"TEST_AUTH":"copy-api","TEST_WAKE":"copy-wake"}""")
        assertFailsWith<MissingCredential> {
            credentials.resolveGrafana(token.copy(file = Credentials.SharedTelemetry), override.url)
        }
        assertFailsWith<MissingCredential> {
            credentials.resolveGrafana(assertNotNull(override.wake).token.copy(file = Credentials.SharedTelemetry), override.url)
        }
        Files.createSymbolicLink(local.toPath(), local.parentFile.toPath().relativize(workspaceCopy.toPath()))
        assertFailsWith<MissingCredential> { credentials.resolveGrafana(token, override.url) }
    }

    @Test fun rejectsForeignPlannedDestinationBeforeAuthOrWake() = runBlocking {
        val client = GrafanaClient("https://grafana.example", { error("Unexpected auth") }, { error("Unexpected wake") })
        val request = PlannedRequest("POST", "https://override.example/api/dashboards/db", null)
        val plan = WritePlans.plan("grafana:dashboard:local", request, null, null)
        val failure = assertFailsWith<IllegalStateException> { client.apply(plan, plan.digest) }
        assertEquals("Grafana origin mismatch", failure.message)
    }

    @Test fun aRefusedResponseOnlyReportsItsHttpStatus() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"synthetic-response-text"}"""))
        server.start()
        val client = GrafanaClient(server.url("/").toString().trimEnd('/'), { "Bearer synthetic-token" })
        val error = assertFailsWith<GrafanaFailure> { runBlocking { client.health() } }
        assertEquals("Grafana answered HTTP 403", error.message)
        assertEquals(null, error.cause)
    }

    private val live = """{"dashboard":{"id":7,"uid":"ops","title":"Operations","version":3,"panels":[]},"meta":{"version":3}}"""
    private val saved = mutableListOf<String>()
    private var writeReply = """{"id":7,"uid":"ops","status":"success","version":4,"url":"/d/ops"}"""

    private fun serving(check: suspend (GrafanaClient) -> Unit) = MockWebServer().use { server ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.getHeader("Authorization") != "Bearer fixture-token" -> MockResponse().setResponseCode(401).setBody("""{"message":"Unauthorized"}""")
                request.path == "/api/dashboards/uid/ops" -> MockResponse().setBody(live)
                request.path == "/api/dashboards/uid/new" -> MockResponse().setResponseCode(404).setBody("""{"message":"Dashboard not found"}""")
                request.path == "/api/folders/dev" -> MockResponse().setResponseCode(404).setBody("""{"message":"folder not found"}""")
                request.path == "/api/dashboards/db" && request.method == "POST" -> {
                    saved += request.body.readUtf8()
                    MockResponse().setBody(writeReply)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        runBlocking { check(GrafanaClient(server.url("/").toString().trimEnd('/'), { "Bearer fixture-token" })) }
    }

    @Test fun plansADashboardAgainstTheLiveVersion() = serving { grafana ->
        val plan = grafana.planDashboard(JsonObject(mapOf("uid" to JsonPrimitive("ops"), "title" to JsonPrimitive("Operations 2"),
            "panels" to Json.parseToJsonElement("[]"))), "dev", "retitle")
        assertTrue(plan.exists)
        assertEquals(listOf(FieldChange("title", JsonPrimitive("Operations"), JsonPrimitive("Operations 2"))), plan.changes)
        assertEquals("3", plan.liveVersion)
        val dashboard = plan.request.body!!.jsonObject.getValue("dashboard").jsonObject
        assertEquals("3", dashboard.getValue("version").jsonPrimitive.content, "the write carries the version it was planned against")
        assertEquals("7", dashboard.getValue("id").jsonPrimitive.content)
    }

    @Test fun appliesExactlyThePlannedRequest() = serving { grafana ->
        val plan = grafana.planDashboard(JsonObject(mapOf("uid" to JsonPrimitive("ops"), "title" to JsonPrimitive("Operations 2"))), null, "retitle")
        val receipt = grafana.apply(plan, plan.digest)
        assertEquals("4", receipt.remoteVersion)
        assertEquals(plan.request.body, Json.parseToJsonElement(saved.single()))
    }

    @Test fun writeReceiptIgnoresProviderControlledStrings() = serving { grafana ->
        val plan = grafana.planDashboard(JsonObject(mapOf("uid" to JsonPrimitive("ops"))), null, "save")
        writeReply = """{"version":"synthetic-reflection","updated":"synthetic-reflection","uid":"synthetic-reflection"}"""
        assertEquals(null, grafana.apply(plan, plan.digest).remoteVersion)
    }

    @Test fun refusesARequestThatChangedAfterApproval() = serving { grafana ->
        val plan = grafana.planDashboard(JsonObject(mapOf("uid" to JsonPrimitive("ops"), "title" to JsonPrimitive("Operations 2"))), null, "retitle")
        val tampered = plan.copy(request = plan.request.copy(url = plan.request.url.replace("/db", "/db?overwrite=true")))
        assertFailsWith<IllegalStateException> { grafana.apply(tampered, plan.digest) }
        assertTrue(saved.isEmpty())
    }

    @Test fun plansCreationWhenNothingIsLive() = serving { grafana ->
        val dashboard = grafana.planDashboard(JsonObject(mapOf("uid" to JsonPrimitive("new"), "title" to JsonPrimitive("New"))), null, "create")
        assertFalse(dashboard.exists)
        val folder = grafana.planFolder("dev", "Development")
        assertEquals("POST", folder.request.method)
        assertFalse(folder.exists)
    }

    @Test fun resolvesItsCredentialByName() {
        val workspace = Files.createTempDirectory("grafana-site").toFile()
        try {
            File(workspace, "config").mkdirs()
            File(workspace, "config/telemetry.json").writeText("""{"GRAFANA_TOKEN":"fixture-token"}""")
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("""{"database":"ok"}"""))
                server.start()
                val site = GrafanaSite(server.url("/").toString(), token = CredentialName("config/telemetry.json", "GRAFANA_TOKEN"))
                runBlocking { GrafanaClient.of(workspace, site).health() }
                assertEquals("Bearer fixture-token", server.takeRequest().getHeader("Authorization"))
            }
        } finally {
            workspace.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
