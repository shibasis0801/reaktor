package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.mcp.*
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.test.*

class LoopbackMcpServerTest {
    @Test fun browserPairingCannotReachTheOwnerAndCanBeRevoked() {
        val ownerToken = "owner-".repeat(8)
        val browserToken = "browser-".repeat(8)
        var pairing: Pair<String, String>? = "https://manna.ac" to browserToken
        val browser = BrowserMcpEndpoint({ pairing }, ReaktorMcpServer("inference", "1", "", listOf(
            McpTool("inference.ask", "Question", emptyObjectSchema(), readOnly = false, idempotent = false) { buildJsonObject { put("reply", "answer") } },
        )))
        val client = HttpClient.newHttpClient()
        LoopbackMcpServer.start(0, { registry() }, ownerToken, post = { _, _ -> error("Browser must never reach owner operations") }, browser = browser).use { server ->
            fun send(path: String, origin: String?, token: String?, method: String = "POST"): HttpResponse<String> {
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}$path"))
                    .header("Access-Control-Request-Private-Network", "true")
                origin?.let { request.header("Origin", it) }; token?.let { request.header("Authorization", "Bearer $it") }
                return client.send(request.method(method, if (method == "OPTIONS") HttpRequest.BodyPublishers.noBody()
                    else HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).build(), HttpResponse.BodyHandlers.ofString())
            }
            val preflight = send("/browser/mcp", "https://manna.ac", null, "OPTIONS")
            assertEquals(204, preflight.statusCode())
            assertEquals("https://manna.ac", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null))
            assertEquals("true", preflight.headers().firstValue("Access-Control-Allow-Private-Network").orElse(null))
            assertEquals(401, send("/browser/mcp", "https://manna.ac", null).statusCode())
            assertEquals(401, send("/browser/mcp", "https://manna.ac", ownerToken).statusCode())
            for (origin in listOf(null, "https://evil.manna.ac", "https://attacker.example", "null"))
                assertEquals(403, send("/browser/mcp", origin, browserToken).statusCode())
            for (path in listOf("/mcp", "/operations", "/run"))
                assertEquals(403, send(path, "https://manna.ac", browserToken).statusCode())
            assertEquals(401, send("/mcp", null, browserToken).statusCode())
            val tools = Json.parseToJsonElement(send("/browser/mcp", "https://manna.ac", browserToken).body()).jsonObject
                .getValue("result").jsonObject.getValue("tools").jsonArray
            assertEquals(listOf("inference.ask"), tools.map { it.jsonObject.getValue("name").jsonPrimitive.content })
            pairing = null
            assertEquals(403, send("/browser/mcp", "https://manna.ac", browserToken).statusCode())
        }
    }

    @Test fun reaktorPlusDiscoveryIssuesOnlyOriginScopedInferenceCredentials() {
        val owner = "owner-".repeat(8)
        val tokens = mapOf("https://manna.ac" to "manna-".repeat(8), "https://reaktor.build" to "docs-".repeat(8))
        val browser = BrowserMcpEndpoint({ null }, ReaktorMcpServer("inference", "1", "", listOf(
            McpTool("inference.ask", "Question", emptyObjectSchema(), readOnly = false, idempotent = false) { buildJsonObject { put("reply", "answer") } },
        )), tokens)
        HttpClient.newHttpClient().use { client ->
            LoopbackMcpServer.start(0, { registry() }, owner, post = { _, _ -> error("No engineering access") }, browser = browser).use { server ->
                fun send(path: String, origin: String?, token: String? = null, method: String = "GET"): HttpResponse<String> {
                    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}$path"))
                        .header("Access-Control-Request-Private-Network", "true")
                    origin?.let { request.header("Origin", it) }
                    token?.let { request.header("Authorization", "Bearer $it") }
                    return client.send(request.method(method, if (method == "POST") HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                        else HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
                }
                for ((origin, token) in tokens) {
                    val discovery = send("/reaktor-plus/v1", origin)
                    assertEquals(200, discovery.statusCode())
                    assertEquals(origin, discovery.headers().firstValue("Access-Control-Allow-Origin").orElse(null))
                    assertEquals("no-store", discovery.headers().firstValue("Cache-Control").orElse(null))
                    val value = Json.parseToJsonElement(discovery.body()).jsonObject
                    assertEquals(JsonPrimitive("reaktor-plus"), value["service"])
                    assertEquals(JsonPrimitive(token), value["token"])
                    assertFalse(discovery.body().contains(owner))
                    assertEquals(204, send("/reaktor-plus/v1", origin, method = "OPTIONS").statusCode())
                    val tools = send("/browser/mcp", origin, token, "POST")
                    assertEquals(200, tools.statusCode())
                    assertTrue(tools.body().contains("inference.ask")); assertFalse(tools.body().contains("control_plane"))
                    assertEquals(401, send("/browser/mcp", origin, owner, "POST").statusCode())
                    assertEquals(403, send("/mcp", origin, token, "POST").statusCode())
                }
                for (origin in listOf(null, "null", "https://evil.manna.ac", "https://manna.ac.attacker.example")) {
                    val refused = send("/reaktor-plus/v1", origin)
                    assertEquals(403, refused.statusCode())
                    assertFalse(refused.headers().firstValue("Access-Control-Allow-Origin").isPresent)
                }
                assertEquals(401, send("/browser/mcp", "https://manna.ac", tokens.getValue("https://reaktor.build"), "POST").statusCode())
                assertEquals(401, send("/mcp", null, tokens.getValue("https://manna.ac"), "POST").statusCode())
            }
        }
    }

    @Test fun closingServersStopsEveryThreadTheyStarted() {
        val owned = setOf("reaktor-mcp-http", "HTTP-Dispatcher", "idle-timeout-task")
        fun running() = Thread.getAllStackTraces().keys.count { it.isAlive && it.name in owned }
        fun settle(expected: (Int) -> Boolean): Int {
            val deadline = System.nanoTime() + 10_000_000_000L
            var count = running()
            while (!expected(count) && System.nanoTime() < deadline) { Thread.sleep(20); count = running() }
            return count
        }
        val baseline = running()
        val servers = List(3) { LoopbackMcpServer.start(0, { registry() }) }
        servers.forEach { server -> assertFalse(LoopbackMcpReadClient(server.port()).inspect().tools.isEmpty()) }
        assertTrue(settle { it >= baseline + 3 * owned.size } >= baseline + 3 * owned.size)
        servers.forEach(LoopbackMcpServer::close)
        assertTrue(settle { it <= baseline } <= baseline)
    }

    @Test fun clientNegotiatesAndCallsTheReadOnlyRegistry() {
        LoopbackMcpServer.start(0, { registry() }).use { server ->
            val client = LoopbackMcpReadClient(server.port())
            val inspection = client.inspect()
            assertEquals("tooling-test", inspection.server["serverInfo"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
            assertEquals(listOf("echo"), inspection.tools.map { it["name"]?.jsonPrimitive?.content })
            assertFalse(client.callTool("echo", buildJsonObject { put("value", "hello") }).toString().isBlank())
        }
    }

    @Test fun runReadsRemainAvailableWhileOperationsWait() {
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        val token = "test-token-".repeat(4)
        val client = HttpClient.newHttpClient()
        LoopbackMcpServer.start(0, { registry() }, bearerToken = token, post = { _, _ ->
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            LoopbackHttpResponse(buildJsonObject { put("completed", true) })
        }, read = { _, _ -> LoopbackHttpResponse(buildJsonObject { put("state", "Running") }) }).use { server ->
            fun request(path: String) = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}$path"))
                .timeout(Duration.ofSeconds(3))
            val operations = (1..4).map {
                client.sendAsync(request("/operations").header("Authorization", "Bearer $token")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString())
            }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertEquals(401, client.send(request("/run").GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode())
                val response = client.send(request("/run").header("Authorization", "Bearer $token").GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                assertEquals(200, response.statusCode())
                assertEquals("Running", Json.parseToJsonElement(response.body()).jsonObject["state"]?.jsonPrimitive?.content)
            } finally {
                release.countDown()
            }
            operations.forEach { assertEquals(200, it.get(3, TimeUnit.SECONDS).statusCode()) }
        }
    }

    @Test fun rejectsRemoteHostOriginUnsupportedProtocolAndOversizedBodies() {
        LoopbackMcpServer.start(0, { registry() }).use { server ->
            fun request(headers: String, body: String = "{}"): String = Socket("127.0.0.1", server.port()).use { socket ->
                socket.soTimeout = 5000
                val payload = "POST /mcp HTTP/1.1\r\n$headers\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                socket.getOutputStream().write(payload.toByteArray())
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(request("Host: attacker.example").contains("403"))
            assertTrue(request("Host: localhost\r\nOrigin: https://attacker.example").contains("403"))
            assertTrue(request("Host: localhost\r\nMCP-Protocol-Version: unsupported").contains("400"))
            assertTrue(request("Host: localhost", "x".repeat(1_048_577)).contains("413"))
        }
    }

    @Test fun aDetachedMcpOwnerCanRefuseWithoutConstructingAnotherHandler() {
        val attached = java.util.concurrent.atomic.AtomicBoolean(false)
        val handlers = java.util.concurrent.atomic.AtomicInteger()
        val intercepted = java.util.concurrent.atomic.AtomicInteger()
        HttpClient.newHttpClient().use { client ->
            LoopbackMcpServer.start(0, { handlers.incrementAndGet(); registry() }, post = { _, _ -> null },
                postWithHeaders = { path, _, _ ->
                    intercepted.incrementAndGet()
                    if (path == "/mcp" && !attached.get()) LoopbackHttpResponse(JsonNull, 404) else null
                }).use { server ->
                fun send(version: String? = null): HttpResponse<String> {
                    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}/mcp"))
                    version?.let { request.header("MCP-Protocol-Version", it) }
                    return client.send(request.POST(HttpRequest.BodyPublishers.ofString(
                        """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).build(), HttpResponse.BodyHandlers.ofString())
                }
                assertEquals(404, send().statusCode())
                assertEquals(0, handlers.get())
                attached.set(true)
                assertEquals(200, send().statusCode())
                assertEquals(1, handlers.get())
                assertEquals(400, send("unsupported").statusCode())
                assertEquals(2, intercepted.get())
                assertEquals(1, handlers.get())
            }
        }
    }

    @Test fun closeReleasesTheBoundPortAndIsIdempotent() {
        val server = LoopbackMcpServer.start(0, { registry() })
        val port = server.port()
        server.close(); server.close()
        LoopbackMcpServer.start(port, { registry() }).close()
    }

    @Test fun acceptedNotificationsReturnHttp202WithZeroByteEmptyBodyOnDirectAndCustomRoutes() {
        val notification = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        HttpClient.newHttpClient().use { client ->
            // Direct /mcp route handled by LoopbackMcpServer
            LoopbackMcpServer.start(0, { registry() }).use { server ->
                val direct = client.send(
                    HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}/mcp"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(notification))
                        .build(),
                    HttpResponse.BodyHandlers.ofByteArray(),
                )
                assertEquals(202, direct.statusCode())
                assertEquals(0, direct.body().size, "HTTP 202 notification must return a 0-byte empty body")
            }

            // Custom postWithHeaders route returning LoopbackHttpResponse(body = null, status = 202)
            LoopbackMcpServer.start(
                port = 0,
                mcp = { registry() },
                post = { _, _ -> null },
                postWithHeaders = { path, body, _ ->
                    if (path == "/mcp" || path == "/projects/demo/mcp") {
                        val response = registry().handle(body)
                        LoopbackHttpResponse(
                            body = response,
                            status = if (response == null) 202 else 200,
                            headers = mapOf("MCP-Protocol-Version" to REAKTOR_MCP_PROTOCOL_VERSION),
                        )
                    } else {
                        null
                    }
                },
            ).use { server ->
                for (path in listOf("/mcp", "/projects/demo/mcp")) {
                    val custom = client.send(
                        HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}$path"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(notification))
                            .build(),
                        HttpResponse.BodyHandlers.ofByteArray(),
                    )
                    assertEquals(202, custom.statusCode(), "Expected 202 for $path")
                    assertEquals(0, custom.body().size, "Expected 0-byte empty body for $path, got '${custom.body().decodeToString()}'")
                    assertEquals(
                        REAKTOR_MCP_PROTOCOL_VERSION,
                        custom.headers().firstValue("MCP-Protocol-Version").orElse(null),
                    )
                }
            }
        }
    }

    private fun registry() = ReaktorMcpServer("tooling-test", "1", "Read only", listOf(
        McpTool("echo", "Read supplied arguments", objectSchema(mapOf("value" to stringSchema("Value"))), readOnly = true, idempotent = true) { it },
    ))
}
