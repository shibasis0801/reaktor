package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.mcp.MCP_REQUEST_VERSION
import dev.shibasis.reaktor.mcp.MCP_TASKS_VERSION
import dev.shibasis.reaktor.mcp.McpCatalogue
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.listen
import dev.shibasis.reaktor.service.contract.toRouter
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpStreamableHttpTest {
    private val seen = CopyOnWriteArrayList<JsonObject>()
    private val opened = CopyOnWriteArrayList<String>()
    private val closed = CopyOnWriteArrayList<String>()
    private val writing = CountDownLatch(1)
    private val permitWrite = CountDownLatch(1)
    private val writes = AtomicInteger()
    private val logs = CopyOnWriteArrayList<String>()
    private val server = ReaktorMcpServer("workspace", "1", "", listOf(
        McpTool("whoami", "Echoes who called", buildJsonObject { put("type", "object") }, readOnly = true, idempotent = true,
            executeWithMeta = { _, metadata -> seen += metadata; JsonPrimitive("ok") }) { JsonPrimitive("ok") },
        McpTool("slow-write", "Writes once", buildJsonObject { put("type", "object") }, readOnly = false, idempotent = false) {
            writing.countDown()
            check(permitWrite.await(55, TimeUnit.SECONDS))
            JsonPrimitive(writes.incrementAndGet())
        },
    ))
    private val bestbuds: (String) -> McpHttpScope? = { scope ->
        if (scope != "bestbuds") null else McpHttpScope(server,
            admit = { arrival -> if (arrival.query["seat"] == "blocked") null else buildJsonObject { put("reaktor/caller", arrival.header("Reaktor-Principal") ?: "anonymous") } },
            opened = { opened += it.id }, closed = { closed += it.id })
    }
    private val transport = McpStreamableHttp(scopes = bestbuds)
    private val listening = Served(transport).toRouter().listen("127.0.0.1", 0)
    private val http = HttpClient.newHttpClient()
    private val base get() = "http://127.0.0.1:${listening.port}/mcp/bestbuds"

    @AfterTest fun stop() {
        transport.close()
        listening.close()
    }

    @Test fun eachSessionStampsItsOwnCallerOntoEveryCall() {
        val one = initialize("claude:one")
        val two = initialize("claude:two")
        assertEquals(202, post(rpc("notifications/initialized", id = null), one).statusCode())
        for (session in listOf(one, two)) {
            val called = post(rpc("tools/call", params = buildJsonObject {
                put("name", "whoami"); putJsonObject("arguments") {}; putJsonObject("_meta") { put("reaktor/caller", "forged") }
            }), session)
            assertEquals(200, called.statusCode(), called.body())
        }
        assertEquals(listOf("claude:one", "claude:two"), seen.map { it.getValue("reaktor/caller").jsonPrimitive.content })
        assertEquals(listOf(one, two), seen.map { it.getValue(McpStreamableHttp.SessionKey).jsonPrimitive.content })
        assertEquals(listOf(one, two), opened)
    }

    @Test fun callsOutsideAnOpenSessionAreRefusedAsTheSpecificationSays() {
        assertEquals(400, post(rpc("tools/list")).statusCode())
        assertEquals(404, post(rpc("tools/list"), "unknown").statusCode())
        assertEquals(404, post(initialization(), path = "http://127.0.0.1:${listening.port}/mcp/elsewhere").statusCode())
        assertEquals(403, post(initialization(), path = "$base?seat=blocked").statusCode())
        assertEquals(403, post(initialization(), headers = mapOf("Origin" to "https://example.com")).statusCode())
        assertTrue(opened.isEmpty())
    }

    @Test
    fun sessionIdsDoNotReplacePerRequestAuthentication() {
        val sessionTransport = McpStreamableHttp(
            authenticate = { it.header("Authorization") == "Bearer test" },
            scopes = { McpHttpScope(server, admit = { buildJsonObject {} }) },
        )
        served(sessionTransport) { path ->
            val credential = mapOf("Authorization" to "Bearer test")
            val greeting = post(initialization(), path = path, headers = credential)
            val id = greeting.headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            val call = rpc("tools/call", params = buildJsonObject { put("name", "whoami") })
            val unauthenticatedList = post(rpc("tools/list"), id, path)
            assertEquals(401, unauthenticatedList.statusCode())
            assertTrue(unauthenticatedList.headers().firstValue("WWW-Authenticate").isEmpty)
            assertEquals(401, post(call, id, path).statusCode())
            assertEquals(403, post(call, id, path, mapOf("Authorization" to "Bearer wrong")).statusCode())
            assertTrue(seen.isEmpty())
            assertEquals(200, post(call, id, path, credential).statusCode())
            assertEquals(401, post(call, id, path).statusCode())
            assertEquals(1, seen.size)
        }
    }

    @Test
    fun missingCredentialsReturn401WithoutWwwAuthenticateUnlessOAuthDiscoveryIsConfigured() {
        val defaultAuth = McpStreamableHttp(
            authenticate = { it.header("Authorization") == "Bearer valid-token" },
            scopes = { McpHttpScope(server, admit = { buildJsonObject {} }) },
        )
        served(defaultAuth) { path ->
            val missing = post(initialization(), path = path)
            assertEquals(401, missing.statusCode(), missing.body())
            assertTrue(missing.headers().firstValue("WWW-Authenticate").isEmpty, "Must not emit WWW-Authenticate without OAuth discovery")
            assertContains(missing.body(), "Authorization: Bearer")
            assertContains(missing.body(), "reaktor mcp --stdio")

            val wrong = post(initialization(), path = path, headers = mapOf("Authorization" to "Bearer wrong-token"))
            assertEquals(403, wrong.statusCode(), wrong.body())
            assertTrue(wrong.headers().firstValue("WWW-Authenticate").isEmpty)
            assertContains(wrong.body(), "Authorization: Bearer")
        }

        val oauthAuth = McpStreamableHttp(
            authenticate = { it.header("Authorization") == "Bearer valid-token" },
            oauthDiscoveryConfigured = true,
            scopes = { McpHttpScope(server, admit = { buildJsonObject {} }) },
        )
        served(oauthAuth) { path ->
            val missing = post(initialization(), path = path)
            assertEquals(401, missing.statusCode(), missing.body())
            assertEquals("Bearer", missing.headers().firstValue("WWW-Authenticate").orElse(""))
        }
    }

    @Test fun endingASessionClosesItAndLaterCallsMustInitializeAgain() {
        val session = initialize()
        val ended = http.send(HttpRequest.newBuilder(URI(base)).header("Mcp-Session-Id", session).DELETE().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(204, ended.statusCode())
        assertEquals("", ended.body())
        assertEquals(listOf(session), closed)
        assertEquals(404, post(rpc("tools/list"), session).statusCode())
    }

    @Test fun theEventStreamCarriesNotificationsForItsSession() {
        val session = initialize()
        val listened = post(rpc("subscriptions/listen", params = buildJsonObject {
            putJsonArray("resourceSubscriptions") { add("plan://one") }
            putJsonObject("_meta") { put(MCP_REQUEST_VERSION, MCP_TASKS_VERSION) }
        }), session)
        assertEquals(200, listened.statusCode(), listened.body())
        val stream = http.sendAsync(events(session), HttpResponse.BodyHandlers.ofLines()).get(10, TimeUnit.SECONDS)
        assertEquals(200, stream.statusCode())
        assertEquals("text/event-stream", stream.headers().firstValue("Content-Type").orElse("").substringBefore(';'))
        val data = CompletableFuture.supplyAsync { stream.body().filter { it.startsWith("data:") }.findFirst().orElse("") }
        val deadline = System.currentTimeMillis() + 10_000
        while (transport.sessions("bestbuds").none { it.listening } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        server.notifyResourceUpdated("plan://one")
        assertContains(data.get(10, TimeUnit.SECONDS), "notifications/resources/updated")
        assertEquals(404, http.send(events("unknown"), HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @Test
    fun drainEndsSilentEventStreamsAndWaitsForTheActiveWrite() = kotlinx.coroutines.runBlocking {
        val session = initialize()
        val stream = http.sendAsync(events(session), HttpResponse.BodyHandlers.ofLines()).get(5, TimeUnit.SECONDS)
        val drained = CompletableFuture.supplyAsync { stream.body().use { it.count() } }
        val call = rpc("tools/call", id = 73, params = buildJsonObject {
            put("name", "slow-write")
            putJsonObject("arguments") {}
        })
        val response = CompletableFuture.supplyAsync { post(call, session) }
        try {
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            assertTrue(!transport.drain(50))
            drained.get(5, TimeUnit.SECONDS)
            assertEquals(503, post(initialization()).statusCode())
        } finally {
            permitWrite.countDown()
        }
        assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode())
        assertTrue(transport.drain(5000))
        transport.resumeAdmission()
        assertEquals(200, post(call, session).statusCode())
        assertEquals(1, writes.get())
        transport.close()
        transport.resumeAdmission()
        assertEquals(503, post(initialization()).statusCode())
    }

    @Test fun endingASessionEndsItsEventStream() {
        val session = initialize()
        val stream = http.sendAsync(events(session), HttpResponse.BodyHandlers.ofLines()).get(10, TimeUnit.SECONDS)
        val drained = CompletableFuture.supplyAsync { stream.body().count() }
        val deadline = System.currentTimeMillis() + 10_000
        while (transport.sessions("bestbuds").none { it.listening } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val ended = http.send(HttpRequest.newBuilder(URI(base)).header("Mcp-Session-Id", session).DELETE().build(), HttpResponse.BodyHandlers.discarding())
        assertEquals(204, ended.statusCode())
        assertTrue(drained.get(10, TimeUnit.SECONDS) >= 1)
    }

    @Test fun idleSessionsSuspendWhileListenersStay() {
        val idle = initialize()
        val listened = initialize("claude:two")
        val stream = http.sendAsync(events(listened), HttpResponse.BodyHandlers.ofLines()).get(10, TimeUnit.SECONDS)
        assertEquals(200, stream.statusCode())
        val deadline = System.currentTimeMillis() + 10_000
        while (transport.sessions("bestbuds").none { it.listening } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        transport.expire(0, System.currentTimeMillis() + 1000)
        assertEquals(listOf(idle), closed)
        assertEquals(listOf(listened), transport.sessions("bestbuds").map { it.id })
        val resumed = post(rpc("tools/list"), idle)
        assertEquals(200, resumed.statusCode())
        assertEquals(idle, resumed.headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow())
        assertEquals(200, post(rpc("tools/list"), listened).statusCode())
        stream.body().close()
    }

    @Test fun aRestartedTransportResumesTheSessionsItsTableKept() {
        val table = McpSessionFile(Files.createTempDirectory("mcp-sessions").resolve("sessions.json"))
        val whoami = rpc("tools/call", params = buildJsonObject { put("name", "whoami"); putJsonObject("arguments") {} })
        val session = served(McpStreamableHttp(table, scopes = bestbuds)) { path ->
            val response = post(initialization(), path = path, headers = mapOf("Reaktor-Principal" to "claude:kept"))
            response.headers().firstValue("Mcp-Session-Id").orElseThrow()
        }
        served(McpStreamableHttp(table, scopes = bestbuds)) { path ->
            assertEquals(200, post(whoami, session, path).statusCode())
            assertEquals("claude:kept", seen.last().getValue("reaktor/caller").jsonPrimitive.content)
            assertEquals(session, seen.last().getValue(McpStreamableHttp.SessionKey).jsonPrimitive.content)
        }
        served(McpStreamableHttp(table, scopes = bestbuds)) { path ->
            assertEquals(204, http.send(HttpRequest.newBuilder(URI(path)).header("Mcp-Session-Id", session).DELETE().build(), HttpResponse.BodyHandlers.discarding()).statusCode())
        }
        served(McpStreamableHttp(table, scopes = bestbuds)) { path -> assertEquals(404, post(whoami, session, path).statusCode()) }
    }

    @Test fun anIdleSessionKeepsItsIdAndCallerAfterTwentyFourHoursAndARestart() {
        val directory = Files.createTempDirectory("mcp-idle-session")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val clock = AtomicLong(System.currentTimeMillis())
        val idleMillis = Duration.ofMinutes(30).toMillis()
        val original = McpStreamableHttp(table, clock = clock::get, scopes = bestbuds)
        val whoami = rpc("tools/call", params = buildJsonObject { put("name", "whoami") })
        try {
            val session = served(original) { path ->
                val id = post(initialization(), path = path, headers = mapOf("Reaktor-Principal" to "claude:retained"))
                    .headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
                clock.addAndGet(idleMillis + 1)
                original.expire(idleMillis)
                assertTrue(original.sessions("bestbuds").isEmpty())
                assertEquals(id, table.read().single().id)
                id
            }
            clock.addAndGet(Duration.ofHours(24).toMillis() - idleMillis - 1)
            served(McpStreamableHttp(table, clock = clock::get, scopes = bestbuds)) { path ->
                val resumed = post(whoami, session, path)
                assertEquals(200, resumed.statusCode(), resumed.body())
                assertEquals(session, resumed.headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow())
                assertEquals("claude:retained", seen.single().getValue("reaktor/caller").jsonPrimitive.content)
                assertEquals(listOf(session, session), opened.toList())
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun deletingASuspendedSessionForgetsItsIdAcrossARestart() {
        val directory = Files.createTempDirectory("mcp-suspended-delete")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val idle = McpStreamableHttp(table, scopes = bestbuds)
        try {
            val session = served(idle) { path ->
                val id = post(initialization(), path = path).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
                idle.expire(0, System.currentTimeMillis() + 1_000)
                assertTrue(idle.sessions("bestbuds").isEmpty())
                assertEquals(id, table.read().single().id)
                val delete = HttpRequest.newBuilder(URI(path)).header(McpStreamableHttp.SessionHeader, id).DELETE().build()
                assertEquals(204, http.send(delete, HttpResponse.BodyHandlers.discarding()).statusCode())
                assertTrue(table.read().isEmpty())
                id
            }
            served(McpStreamableHttp(table, scopes = bestbuds)) { path ->
                assertEquals(404, post(rpc("tools/list"), session, path).statusCode())
            }
            assertEquals(listOf(session), opened.toList())
            assertEquals(listOf(session), closed.toList())
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun retainedRecordsStayWithinCapacityAndOversizedMetadataIsRefused() {
        val directory = Files.createTempDirectory("mcp-session-capacity")
        val file = directory.resolve("sessions.json")
        val table = McpSessionFile(file)
        val now = System.currentTimeMillis()
        val records = List(McpStreamableHttp.Capacity) { McpSessionRecord(UUID.randomUUID().toString(), "bestbuds", buildJsonObject {}, now) }
        val largeStamp = buildJsonObject { put("large", "x".repeat(McpStreamableHttp.MaxRecordBytes)) }
        val invalid = McpSessionRecord(UUID.randomUUID().toString(), "bestbuds", largeStamp, now)
        val extra = McpSessionRecord(UUID.randomUUID().toString(), "bestbuds", buildJsonObject {}, now - 1)
        table.write(records + invalid + extra)
        val scopes: (String) -> McpHttpScope? = { McpHttpScope(server, admit = {
            if (it.query["large"] == "1") largeStamp else buildJsonObject {}
        }) }
        try {
            served(McpStreamableHttp(table, clock = { now }, scopes = scopes)) { path ->
                val existing = records.first().id
                assertEquals(records.map { it.id }.toSet(), table.read().map { it.id }.toSet())
                assertEquals(503, post(initialization(), path = path).statusCode())
                assertEquals(200, post(rpc("ping"), existing, path).statusCode())
                val delete = HttpRequest.newBuilder(URI(path)).header(McpStreamableHttp.SessionHeader, existing).DELETE().build()
                assertEquals(204, http.send(delete, HttpResponse.BodyHandlers.discarding()).statusCode())
                assertEquals(400, post(initialization(), path = "$path?large=1").statusCode())
                assertEquals(200, post(initialization(), path = path).statusCode())
                assertEquals(records.size, table.read().size)
                assertTrue(Files.size(file) <= records.size.toLong() * (McpStreamableHttp.MaxRecordBytes + 1) + 1)
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun initializeWaitsForAWorkspaceThatIsStillMounting() {
        val mountsAt = System.currentTimeMillis() + 1_500
        val mounting: (String) -> McpHttpScope? = { scope -> if (System.currentTimeMillis() < mountsAt) null else bestbuds(scope) }
        served(McpStreamableHttp(knownScope = { it == "bestbuds" }, scopes = mounting)) { path ->
            val response = post(initialization(), path = path, headers = mapOf("Reaktor-Principal" to "claude:early"))
            assertEquals(200, response.statusCode(), response.body())
        }
    }

    @Test fun aWarmingScopeKeepsOtherScopesResponsiveAndRetriesWithoutInitializing() {
        val directory = Files.createTempDirectory("mcp-mount-test")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val mounted = AtomicBoolean()
        val budget = 1500L
        try {
            val session = served(McpStreamableHttp(table, scopes = bestbuds)) { path ->
                post(initialization(), path = path).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            }
            val scopes: (String) -> McpHttpScope? = { scope -> when {
                scope == "reaktor" -> bestbuds("bestbuds")
                mounted.get() -> bestbuds(scope)
                else -> null
            } }
            served(McpStreamableHttp(table, knownScope = { it == "bestbuds" }, requestMillis = budget, scopes = scopes)) { path ->
                val warming = CompletableFuture.supplyAsync { post(rpc("ping"), session, path) }
                val uri = URI(path)
                Socket(uri.host, uri.port).use { connection ->
                    connection.soTimeout = 5_000
                    connection.getOutputStream().write(("GET ${uri.path} HTTP/1.1\r\nHost: ${uri.authority}\r\n" +
                        "Mcp-Session-Id: $session\r\nAccept: text/event-stream\r\n\r\n").encodeToByteArray())
                    val input = connection.getInputStream().bufferedReader()
                    assertContains(input.readLine(), "102")
                    while (input.readLine().isNotEmpty()) Unit
                    val healthy = post(initialization(), path = path.replace("/bestbuds", "/reaktor"))
                    assertEquals(200, healthy.statusCode())
                    assertFalse(warming.isDone)
                    assertContains(input.readLine(), "503")
                    val headers = generateSequence(input::readLine).takeWhile(String::isNotEmpty).toList()
                    assertTrue(headers.any { it.equals("Retry-After: 1", ignoreCase = true) })
                }
                val retry = warming.get(5, TimeUnit.SECONDS)
                assertEquals(503, retry.statusCode())
                assertEquals("1", retry.headers().firstValue("Retry-After").orElseThrow())
                assertContains(retry.body(), "still mounting")
                mounted.set(true)
                assertEquals(200, post(rpc("ping"), session, path).statusCode())
                val streaming = http.send(events(session, path), HttpResponse.BodyHandlers.ofLines())
                assertEquals(200, streaming.statusCode())
                streaming.body().use { assertEquals(":open", it.findFirst().orElseThrow()) }
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun aStandInAnswersTheHandshakeAtOnceAndTheMountTakesTheSessionOver() {
        val mounted = AtomicBoolean()
        val standIn = McpHttpScope(McpCatalogue.of(server).server("workspace", "1", ""),
            admit = { arrival -> buildJsonObject { put("reaktor/caller", arrival.header("Reaktor-Principal") ?: "anonymous") } })
        val whoami = rpc("tools/call", params = buildJsonObject { put("name", "whoami"); putJsonObject("arguments") {} })
        served(McpStreamableHttp(knownScope = { it == "bestbuds" }, requestMillis = 400, standIn = { if (it == "bestbuds") standIn else null },
            scopes = { scope -> if (mounted.get()) bestbuds(scope) else null })) { path ->
            val started = System.nanoTime()
            val greeted = post(initialization(), path = path, headers = mapOf("Reaktor-Principal" to "claude:early"))
            assertEquals(200, greeted.statusCode(), greeted.body())
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
            assertEquals(server.handle(initialization().toString()), Json.parseToJsonElement(greeted.body()))
            val session = greeted.headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            assertEquals(202, post(rpc("notifications/initialized", id = null), session, path).statusCode())
            val listed = post(rpc("tools/list"), session, path)
            assertEquals(200, listed.statusCode(), listed.body())
            assertEquals(server.handle(rpc("tools/list").toString()), Json.parseToJsonElement(listed.body()))
            assertEquals(200, post(rpc("ping"), session, path).statusCode())
            val early = post(whoami, session, path)
            assertEquals(200, early.statusCode(), early.body())
            assertContains(early.body(), "still mounting")
            assertContains(early.body(), "Nothing ran.")
            assertContains(early.body(), "\"isError\":true")
            assertTrue(seen.isEmpty())
            assertTrue(opened.isEmpty())
            mounted.set(true)
            val called = post(whoami, session, path)
            assertEquals(200, called.statusCode(), called.body())
            assertEquals("claude:early", seen.single().getValue("reaktor/caller").jsonPrimitive.content)
            assertEquals(session, seen.single().getValue(McpStreamableHttp.SessionKey).jsonPrimitive.content)
            assertEquals(listOf(session), opened)
        }
    }

    /** Clients of the sessionless revision keep no session id, so whatever the probe answers must lead to tools. */
    @Test fun aClientThatProbesForTheSessionlessRevisionStillGetsItsTools() {
        assertEquals(listOf("whoami", "slow-write"), toolsAfterProbing(base))
        val standIn = McpHttpScope(McpCatalogue.of(server).server("workspace", "1", ""), admit = { buildJsonObject {} })
        served(McpStreamableHttp(knownScope = { true }, standIn = { standIn }, scopes = { null })) { path ->
            assertEquals(listOf("whoami", "slow-write"), toolsAfterProbing(path))
        }
    }

    private fun toolsAfterProbing(path: String): List<String> {
        val modern = mapOf("MCP-Protocol-Version" to MCP_TASKS_VERSION)
        val sessionless = buildJsonObject { putJsonObject("_meta") { put(MCP_REQUEST_VERSION, MCP_TASKS_VERSION) } }
        val probe = post(rpc("server/discover", params = sessionless), path = path, headers = modern)
        val listed = if (probe.statusCode() == 200) {
            post(rpc("tools/list", params = sessionless), path = path, headers = modern)
        } else {
            val greeted = post(initialization(), path = path)
            post(rpc("tools/list"), greeted.headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow(), path)
        }
        assertEquals(200, listed.statusCode(), listed.body())
        val result = (Json.parseToJsonElement(listed.body()) as JsonObject).getValue("result") as JsonObject
        val tools = result.getValue("tools") as kotlinx.serialization.json.JsonArray
        return tools.map { (it as JsonObject).getValue("name").jsonPrimitive.content }
    }

    @Test fun theEventStreamOfAStandInSessionWaitsForTheMountAndSaysWhenTheToolsChanged() {
        val mounted = AtomicBoolean()
        val older = ReaktorMcpServer("workspace", "1", "", listOf(
            McpTool("whoami", "Echoes who called", buildJsonObject { put("type", "object") }, readOnly = true, idempotent = true) { JsonPrimitive("ok") }))
        val standIn = McpHttpScope(McpCatalogue.of(older).server("workspace", "1", ""), admit = { buildJsonObject {} })
        served(McpStreamableHttp(knownScope = { it == "bestbuds" }, standIn = { if (it == "bestbuds") standIn else null },
            scopes = { scope -> if (mounted.get()) bestbuds(scope) else null })) { path ->
            val session = post(initialization(), path = path).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            val stream = http.sendAsync(events(session, path), HttpResponse.BodyHandlers.ofLines()).get(5, TimeUnit.SECONDS)
            assertEquals(200, stream.statusCode())
            val data = CompletableFuture.supplyAsync { stream.body().filter { it.startsWith("data:") }.findFirst().orElse("") }
            Thread.sleep(300)
            assertFalse(data.isDone)
            assertTrue(opened.isEmpty())
            mounted.set(true)
            assertContains(data.get(5, TimeUnit.SECONDS), "notifications/tools/list_changed")
            assertEquals(listOf(session), opened)
            stream.body().close()
        }
    }

    @Test fun aWarmingMountReturnsUnavailableWithinTwentyFiveSeconds() {
        served(McpStreamableHttp(knownScope = { it == "bestbuds" }, scopes = { null })) { path ->
            val started = System.nanoTime()
            val response = post(initialization(), path = path, timeout = Duration.ofSeconds(25))
            assertEquals(503, response.statusCode(), response.body())
            assertContains(response.body(), "still mounting")
            assertEquals("1", response.headers().firstValue("Retry-After").orElseThrow())
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 23_000..25_000)
        }
    }

    @Test fun aFortySecondWriteCompletesOnARetainedSessionAndReplaysAcrossHandoff() {
        val directory = Files.createTempDirectory("mcp-replay-test")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val call = rpc("tools/call", id = 17, params = buildJsonObject {
            put("name", "slow-write")
            putJsonObject("arguments") {}
        })
        try {
            val session = served(McpStreamableHttp(table, scopes = bestbuds)) { path ->
                post(initialization(), path = path).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            }
            val original = served(McpStreamableHttp(table, scopes = bestbuds, log = logs::add)) { path ->
                val cancelled = CountDownLatch(1)
                val finish = Thread.startVirtualThread {
                    if (writing.await(5, TimeUnit.SECONDS) && !cancelled.await(40, TimeUnit.SECONDS)) {
                        permitWrite.countDown()
                    }
                }
                val answered = try {
                    post(call, session, path, timeout = Duration.ofSeconds(50))
                } finally {
                    cancelled.countDown()
                    finish.join()
                }
                assertEquals(200, answered.statusCode(), answered.body())
                assertContains(answered.body(), "\"result\"")
                assertEquals(1, writes.get())
                answered.body()
            }
            served(McpStreamableHttp(table, scopes = bestbuds, log = logs::add)) { path ->
                val replay = post(call, session, path)
                assertEquals(200, replay.statusCode(), replay.body())
                assertEquals(original, replay.body())
                val changed = JsonObject(call + ("params" to buildJsonObject { put("name", "whoami") }))
                assertEquals(409, post(changed, session, path).statusCode())
                assertEquals(1, writes.get())
            }
            assertTrue(logs.any { entry -> entry.startsWith("MCP request") &&
                listOf("accept_ms=", "lookup_ms=", "mount_ms=", "owner_ms=", "write_ms=").all(entry::contains) })
        } finally {
            permitWrite.countDown()
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun duplicateReservationsLeaveTheOriginalRecordInPlace() {
        val directory = Files.createTempDirectory("mcp-reservation-test")
        try {
            val table = McpSessionFile(directory.resolve("sessions.json"))
            val first = table.replays
            val second = McpSessionFile(directory.resolve("sessions.json")).replays
            val session = java.util.UUID.randomUUID().toString()
            val key = replayDigest("17")
            val reservation = McpReplayRecord("first")
            assertNull(first.read(session, key))
            assertNull(second.read(session, key))
            assertNull(first.reserve(session, key, reservation))
            assertEquals(reservation, second.reserve(session, key, McpReplayRecord("second")))
            val completed = reservation.copy(complete = true, answer = JsonPrimitive(1))
            first.write(session, key, completed)
            assertEquals(completed, second.reserve(session, key, reservation))
            assertEquals(completed, first.read(session, key))
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun expirationPrunesOldFinishedRecordsWhileTheSessionStaysOpen() {
        val directory = Files.createTempDirectory("mcp-replay-expiry-test")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val expiring = McpStreamableHttp(table, retainMillis = 10_000, scopes = bestbuds)
        try {
            served(expiring) { path ->
                val session = post(initialization(), path = path).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
                val old = replayDigest("2")
                val new = replayDigest("3")
                val incomplete = replayDigest("4")
                val finished = McpReplayRecord("complete", complete = true, answer = JsonPrimitive(1))
                val reserved = McpReplayRecord("reserved")
                table.replays.write(session, old, finished)
                table.replays.write(session, new, finished)
                table.replays.write(session, incomplete, reserved)
                val now = System.currentTimeMillis()
                val folder = directory.resolve("sessions.json.requests").resolve(session)
                for (key in listOf(old, incomplete)) Files.setLastModifiedTime(folder.resolve(key), FileTime.fromMillis(now - 11_000))
                expiring.expire(60_000, now)
                assertNull(table.replays.read(session, old))
                assertEquals(finished, table.replays.read(session, new))
                assertEquals(reserved, table.replays.read(session, incomplete))
                assertEquals(200, post(rpc("ping"), session, path).statusCode())
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun replayLimitsPreserveExistingReservationsAndOmitOversizedAnswers() {
        val directory = Files.createTempDirectory("mcp-replay-capacity")
        try {
            val files = McpReplayFiles(directory, maxRecords = 2)
            val session = UUID.randomUUID().toString()
            val first = replayDigest("1")
            val second = replayDigest("2")
            val reservation = McpReplayRecord("reserved")
            assertNull(files.reserve(session, first, reservation))
            assertNull(files.reserve(session, second, reservation))
            assertFailsWith<Unavailable> { files.reserve(session, replayDigest("3"), reservation) }
            assertEquals(reservation, files.reserve(session, first, reservation))
            files.write(session, second, McpReplayRecord("reserved", complete = true, answer = JsonPrimitive("a".repeat(2 * 1024 * 1024))))
            val saved = McpReplayRecord("reserved", complete = true, answerOmitted = true)
            assertEquals(saved, files.reserve(session, second, reservation))
            assertTrue(Files.size(directory.resolve(session).resolve(second)) < 1_024)
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun anExpiredSessionInitializesOnceAndLogsItsEndWithoutHeaders() {
        val expiringTransport = McpStreamableHttp(scopes = bestbuds, log = logs::add)
        val expired = served(expiringTransport) { path ->
            val first = post(initialization(), path = path, headers = mapOf("Reaktor-Principal" to "never-log-this"))
                .headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            expiringTransport.expire(0, System.currentTimeMillis() + McpStreamableHttp.RetainMillis + 1000)
            assertEquals(404, post(rpc("ping"), first, path).statusCode())
            val second = post(initialization(), path = path).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            assertNotEquals(first, second)
            repeat(2) { assertEquals(200, post(rpc("ping"), second, path).statusCode()) }
            assertEquals(listOf(first, second), opened.toList())
            first
        }
        val expiration = logs.single { it.startsWith("MCP session event=expire") }
        listOf("reason=retention-ended", "id=$expired", "scope=bestbuds", "client=test", "age_ms=").forEach { assertContains(expiration, it) }
        assertTrue(logs.none { "never-log-this" in it })
    }

    @Test fun readOnlyToolCallsSkipDiskReplayWritesWhileMutatingAndKeyedCallsPersist() {
        val directory = Files.createTempDirectory("mcp-readonly-replay-test")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val quickWriteCount = AtomicInteger()
        val metaWriteCount = AtomicInteger()
        val localServer = ReaktorMcpServer("workspace", "1", "", listOf(
            McpTool("health", "Read-only check", buildJsonObject { put("type", "object") }, readOnly = true, idempotent = true) { JsonPrimitive("ok") },
            McpTool("mutate", "Mutating write", buildJsonObject { put("type", "object") }, readOnly = false, idempotent = false) {
                JsonPrimitive(quickWriteCount.incrementAndGet())
            },
            McpTool(
                name = "kernel",
                description = "Operation router",
                inputSchema = buildJsonObject { put("type", "object") },
                readOnly = false,
                idempotent = false,
                isMutatingCall = { args ->
                    val op = (args["operation"] as? JsonPrimitive)?.contentOrNull
                    op == null || op !in setOf("plan.list", "operation.catalog")
                },
            ) { args ->
                val op = (args["operation"] as? JsonPrimitive)?.contentOrNull
                if (op == "plan.write") JsonPrimitive(metaWriteCount.incrementAndGet()) else JsonPrimitive("read-ok")
            },
        ))
        val scopes: (String) -> McpHttpScope? = { scope ->
            if (scope != "workspace") null else McpHttpScope(localServer, admit = { buildJsonObject {} })
        }
        try {
            val transport = McpStreamableHttp(table, scopes = scopes)
            val listening = Served(transport).toRouter().listen("127.0.0.1", 0)
            val endpoint = "http://127.0.0.1:${listening.port}/mcp/workspace"
            try {
                val session = post(initialization(), path = endpoint).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
                val sessionReplayDir = directory.resolve("sessions.json.requests").resolve(session)
                val readOnlyCall = rpc("tools/call", id = 10, params = buildJsonObject {
                    put("name", "health")
                    putJsonObject("arguments") {}
                })
                assertEquals(200, post(readOnlyCall, session, endpoint).statusCode())
                assertFalse(Files.exists(sessionReplayDir), "Read-only tool calls without Idempotency-Key must not write replay files")

                val metaReadOnlyCall = rpc("tools/call", id = 13, params = buildJsonObject {
                    put("name", "kernel")
                    putJsonObject("arguments") { put("operation", "plan.list") }
                })
                assertEquals(200, post(metaReadOnlyCall, session, endpoint).statusCode())
                assertFalse(Files.exists(sessionReplayDir), "Read-only kernel meta-tool calls without Idempotency-Key must skip replay persistence")

                val keyedReadCall = rpc("tools/call", id = 11, params = buildJsonObject {
                    put("name", "health")
                    putJsonObject("arguments") {}
                })
                assertEquals(200, post(keyedReadCall, session, endpoint, headers = mapOf("Idempotency-Key" to "req-11")).statusCode())
                assertTrue(Files.isDirectory(sessionReplayDir), "Idempotency-Key requests must persist replay records")
                assertEquals(true, table.replays.read(session, replayDigest("11"))?.complete)

                val mutateCall = rpc("tools/call", id = 12, params = buildJsonObject {
                    put("name", "mutate")
                    putJsonObject("arguments") {}
                })
                assertEquals(200, post(mutateCall, session, endpoint).statusCode())
                assertEquals(true, table.replays.read(session, replayDigest("12"))?.complete)
                assertEquals(200, post(mutateCall, session, endpoint).statusCode())
                assertEquals(1, quickWriteCount.get())

                val metaMutateCall = rpc("tools/call", id = 14, params = buildJsonObject {
                    put("name", "kernel")
                    putJsonObject("arguments") { put("operation", "plan.write") }
                })
                assertEquals(200, post(metaMutateCall, session, endpoint).statusCode())
                assertEquals(true, table.replays.read(session, replayDigest("14"))?.complete)
                assertEquals(200, post(metaMutateCall, session, endpoint).statusCode())
                assertEquals(1, metaWriteCount.get())
            } finally {
                try { transport.close() } finally { listening.close() }
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun expiredReplayDirectoriesAndStartupOrphansAreRemovedFromDisk() {
        val directory = Files.createTempDirectory("mcp-replay-orphan-test")
        val table = McpSessionFile(directory.resolve("sessions.json"))
        val scopes: (String) -> McpHttpScope? = { scope ->
            if (scope != "workspace") null else McpHttpScope(server, admit = { buildJsonObject {} })
        }
        try {
            val first = McpStreamableHttp(table, retainMillis = 10_000, scopes = scopes)
            val listening = Served(first).toRouter().listen("127.0.0.1", 0)
            val endpoint = "http://127.0.0.1:${listening.port}/mcp/workspace"
            val session = try {
                val id = post(initialization(), path = endpoint).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
                val key = replayDigest("1")
                table.replays.write(id, key, McpReplayRecord("fp", complete = true, answer = JsonPrimitive(1)))
                val folder = directory.resolve("sessions.json.requests").resolve(id)
                val now = System.currentTimeMillis()
                Files.setLastModifiedTime(folder.resolve(key), FileTime.fromMillis(now - 20_000))
                first.expire(60_000, now)
                assertFalse(Files.exists(folder), "Empty session replay directory should be deleted after expiry")
                id
            } finally {
                try { first.close() } finally { listening.close() }
            }

            val requestsRoot = directory.resolve("sessions.json.requests")
            val orphanId = UUID.randomUUID().toString()
            table.replays.write(orphanId, replayDigest("99"), McpReplayRecord("orphan", complete = true, answer = JsonPrimitive(1)))
            val emptyRetained = Files.createDirectories(requestsRoot.resolve(session))
            assertTrue(Files.isDirectory(requestsRoot.resolve(orphanId)))
            assertTrue(Files.isDirectory(emptyRetained))

            McpStreamableHttp(table, retainMillis = 60_000, scopes = scopes).use { restarted ->
                assertFalse(Files.exists(requestsRoot.resolve(orphanId)), "Orphan replay directory must be swept in activate()")
                assertFalse(Files.exists(emptyRetained), "Empty retained replay directory must be swept in activate()")
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun inMemorySessionsClearPendingDeferredsAndBoundReplayCache() {
        val count = AtomicInteger()
        val localServer = ReaktorMcpServer("workspace", "1", "", listOf(
            McpTool("read", "Read", buildJsonObject { put("type", "object") }, readOnly = true, idempotent = true) { JsonPrimitive("ok") },
            McpTool("write", "Write", buildJsonObject { put("type", "object") }, readOnly = false, idempotent = false) {
                JsonPrimitive(count.incrementAndGet())
            },
        ))
        val localTransport = McpStreamableHttp(scopes = { scope ->
            if (scope != "workspace") null else McpHttpScope(localServer, admit = { buildJsonObject {} })
        })
        val listening = Served(localTransport).toRouter().listen("127.0.0.1", 0)
        val endpoint = "http://127.0.0.1:${listening.port}/mcp/workspace"
        try {
            val sessionId = post(initialization(), path = endpoint).headers().firstValue(McpStreamableHttp.SessionHeader).orElseThrow()
            repeat(10) { idx ->
                val call = rpc("tools/call", id = idx + 1, params = buildJsonObject { put("name", "read") })
                assertEquals(200, post(call, sessionId, endpoint).statusCode())
            }
            val session = localTransport.sessions("workspace").single()
            assertEquals(0, session.pendingCount)
            assertEquals(0, session.completedReplayCount)

            repeat(300) { idx ->
                val call = rpc("tools/call", id = 1_000 + idx, params = buildJsonObject { put("name", "write") })
                assertEquals(200, post(call, sessionId, endpoint).statusCode())
            }
            assertEquals(0, session.pendingCount)
            assertTrue(session.completedReplayCount <= 256, "Expected bounded in-memory replay cache, got ${session.completedReplayCount}")
        } finally {
            try { localTransport.close() } finally { listening.close() }
        }
    }

    @Test fun keepAliveReusesConnectionsByDefaultAndHonorsClientConnectionClose() {
        val localTransport = McpStreamableHttp(scopes = { scope ->
            if (scope != "workspace") null else McpHttpScope(server, admit = { buildJsonObject {} })
        })
        val localServer = Served(localTransport).toRouter().listen("127.0.0.1", 0)
        val path = "/mcp/workspace"
        try {
            val initBody = initialization().toString().encodeToByteArray()
            val pingBody = rpc("ping", id = 2).toString().encodeToByteArray()
            Socket("127.0.0.1", localServer.port).use { socket ->
                socket.soTimeout = 5_000
                val out = socket.getOutputStream()
                val input = socket.getInputStream().buffered()

                fun readHeaderLine(): String? {
                    val bytes = java.io.ByteArrayOutputStream()
                    while (true) {
                        val b = input.read()
                        if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.ISO_8859_1)
                        if (b == '\n'.code) break
                        if (b != '\r'.code) bytes.write(b)
                    }
                    return bytes.toString(Charsets.ISO_8859_1)
                }

                fun skipExact(count: Int) {
                    var remaining = count
                    while (remaining > 0) {
                        val b = input.read()
                        if (b < 0) break
                        remaining--
                    }
                }

                fun send(body: ByteArray, session: String? = null, close: Boolean = false): Pair<Int, Map<String, String>> {
                    val req = buildString {
                        append("POST $path HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:${localServer.port}\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Accept: application/json, text/event-stream\r\n")
                        if (session != null) append("${McpStreamableHttp.SessionHeader}: $session\r\n")
                        if (close) append("Connection: close\r\n")
                        append("Content-Length: ${body.size}\r\n\r\n")
                    }
                    out.write(req.encodeToByteArray())
                    out.write(body)
                    out.flush()
                    val statusLine = requireNotNull(readHeaderLine())
                    val status = statusLine.split(' ')[1].toInt()
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = readHeaderLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                    if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                        while (true) {
                            val sizeLine = readHeaderLine()?.substringBefore(';')?.trim() ?: break
                            val chunkSize = sizeLine.toInt(16)
                            if (chunkSize == 0) {
                                readHeaderLine()
                                break
                            }
                            skipExact(chunkSize)
                            readHeaderLine()
                        }
                    } else {
                        skipExact(headers["content-length"]?.toIntOrNull() ?: 0)
                    }
                    return status to headers
                }

                val (initStatus, initHeaders) = send(initBody)
                assertEquals(200, initStatus)
                assertFalse(initHeaders["connection"].equals("close", ignoreCase = true))
                val sessionId = requireNotNull(initHeaders[McpStreamableHttp.SessionHeader.lowercase()])

                val (pingStatus, pingHeaders) = send(pingBody, session = sessionId, close = true)
                assertEquals(200, pingStatus)
                assertEquals("close", pingHeaders["connection"]?.lowercase())
            }
        } finally {
            try { localTransport.close() } finally { localServer.close() }
        }
    }

    @Test fun unmappedStatusCodesFallBackToInternalServerErrorWithoutThrowing() {
        val localTransport = McpStreamableHttp(scopes = { scope ->
            if (scope != "workspace") null else McpHttpScope(server, admit = { throw Rejected(419, "Unmapped status") })
        })
        val localServer = Served(localTransport).toRouter().listen("127.0.0.1", 0)
        val endpoint = "http://127.0.0.1:${localServer.port}/mcp/workspace"
        try {
            val response = post(initialization(), path = endpoint)
            assertEquals(500, response.statusCode(), response.body())
            assertContains(response.body(), "Unmapped status")
        } finally {
            try { localTransport.close() } finally { localServer.close() }
        }
    }

    private fun <T> served(transport: McpStreamableHttp, block: (String) -> T): T {
        val listening = Served(transport).toRouter().listen("127.0.0.1", 0)
        try { return block("http://127.0.0.1:${listening.port}/mcp/bestbuds") } finally { try { transport.close() } finally { listening.close() } }
    }

    private fun initialize(principal: String = "claude:one"): String {
        val response = post(initialization(), headers = mapOf("Reaktor-Principal" to principal))
        assertEquals(200, response.statusCode(), response.body())
        return response.headers().firstValue("Mcp-Session-Id").orElseThrow()
    }

    private fun initialization() = rpc("initialize", params = buildJsonObject {
        put("protocolVersion", "2025-06-18")
        putJsonObject("capabilities") {}
        putJsonObject("clientInfo") { put("name", "test"); put("version", "1") }
    })

    private fun rpc(method: String, id: Int? = 1, params: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
        put("jsonrpc", "2.0")
        id?.let { put("id", it) }
        put("method", method)
        put("params", params)
    }

    private fun events(session: String, path: String = base) = HttpRequest.newBuilder(URI(path)).timeout(java.time.Duration.ofSeconds(6)).header("Accept", "text/event-stream").header("Mcp-Session-Id", session).GET().build()

    private fun post(
        body: JsonObject, session: String? = null, path: String = base, headers: Map<String, String> = emptyMap(),
        timeout: Duration = Duration.ofSeconds(8),
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI(path)).timeout(timeout).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        session?.let { request.header("Mcp-Session-Id", it) }
        headers.forEach { (name, value) -> request.header(name, value) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
