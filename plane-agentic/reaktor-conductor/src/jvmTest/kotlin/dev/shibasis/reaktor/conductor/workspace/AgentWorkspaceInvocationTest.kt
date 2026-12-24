package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.hybrid.AgentRemoteProfile
import dev.shibasis.reaktor.conductor.workspace.hybrid.AgentRemoteWorkspace
import dev.shibasis.reaktor.conductor.workspace.mcp.agentWorkspaceTools
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceOperations
import dev.shibasis.reaktor.mcp.McpMessageHandler
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.emptyObjectSchema
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.mcp.LoopbackMcpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class AgentWorkspaceInvocationTest {
    @Test
    fun failingOperationUnbindStillReleasesWorkspaceOwnership() {
        val root = Files.createTempDirectory("conductor-close-owner").toRealPath()
        val directory = root.resolve("state")
        val failure = IllegalStateException("Operation unbind failed")
        try {
            val owner = AgentWorkspaceConnection.open(
                root.toFile(), directory, runtimes = emptyMap(), discover = { ProviderCapability(it) },
                bindOperations = { AutoCloseable { throw failure } },
            )
            assertSame(failure, assertFailsWith<IllegalStateException> { owner.close() })
            assertFalse(Files.exists(directory.resolve("owner.json")))
            AgentWorkspaceConnection.open(
                root.toFile(), directory, runtimes = emptyMap(), discover = { ProviderCapability(it) },
            ).use { assertTrue(it.ownsService) }
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    @Test fun pinnedOwnerRejectsAReplacementBeforeSendingAnyOperation() = runBlocking {
        val root = Files.createTempDirectory("conductor-pinned-owner").toRealPath()
        val directory = root.resolve("state")
        try {
            AgentWorkspaceConnection.open(root.toFile(), directory, runtimes = emptyMap(), discover = { ProviderCapability(it) }).use { owner ->
                val original = Files.readString(directory.resolve("owner.json"))
                AgentWorkspaceConnection.open(root.toFile(), directory, allowStart = false).use { client ->
                    client.pinIncarnation(owner.incarnation)
                    assertEquals(root.toString(), client.info().workspaceRoot)
                    val replaced = ConductorJson.parseToJsonElement(original).jsonObject +
                        ("incarnation" to JsonPrimitive("22222222-2222-2222-2222-222222222222"))
                    Files.writeString(directory.resolve("owner.json"), JsonObject(replaced).toString())
                    try {
                        val failure = assertFailsWith<IllegalStateException> { client.info() }
                        assertTrue("Workspace owner changed" in failure.message.orEmpty())
                    } finally { Files.writeString(directory.resolve("owner.json"), original) }
                    assertEquals(root.toString(), client.info().workspaceRoot)
                }
                assertEquals(root.toString(), owner.info().workspaceRoot)
            }
        } finally { root.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun nativeWorkspaceOnlyInjectsTheHostSuppliedMcpServer() {
        val root = Files.createTempDirectory("conductor-host-bridge").toRealPath()
        try {
            val absent = root.resolve("absent")
            assertFailsWith<IllegalArgumentException> {
                AgentWorkspaceConnection.open(root.toFile(), absent, allowStart = false, discover = { error("Must not probe a runtime") })
            }
            assertFalse(Files.exists(absent))
            Files.createDirectory(absent)
            Files.writeString(absent.resolve("owner.json"), buildJsonObject {
                put("version", 1); put("workspaceRoot", root.toString()); put("port", 9); put("token", "n".repeat(32)); put("invocationVersion", 1)
            }.toString())
            Files.writeString(absent.resolve("owner.lock"), "")
            assertFailsWith<IllegalStateException> {
                AgentWorkspaceConnection.open(root.toFile(), absent, allowStart = false, discover = { error("Must not probe a runtime") })
            }
            assertEquals(2L, Files.list(absent).use { it.count() })
            for (served in listOf(null, buildJsonObject { put("type", "http"); put("url", "http://127.0.0.1:9/mcp/fixture?seat=spawned") })) {
                val directory = root.resolve(if (served == null) "standalone" else "hosted")
                var owners = 0
                AgentWorkspaceConnection.open(root.toFile(), directory, discover = { ProviderCapability(it) },
                    graphOwner = {
                        FileChannel.open(directory.resolve("owner.lock"), WRITE).use { channel ->
                            assertFailsWith<java.nio.channels.OverlappingFileLockException> { channel.tryLock() }
                        }
                        owners++
                        null
                    }, harnessMcp = served).use {
                    val endpoint = Files.readAllBytes(directory.resolve("owner.json"))
                    val record = ConductorJson.parseToJsonElement(endpoint.decodeToString()).jsonObject
                    assertEquals(2, record.getValue("version").jsonPrimitive.int)
                    assertEquals(ProcessHandle.current().pid(), record.getValue("processId").jsonPrimitive.long)
                    assertEquals("service", record.getValue("hostKind").jsonPrimitive.content)
                    assertEquals(64, record.getValue("catalogDigest").jsonPrimitive.content.length)
                    assertTrue(AgentWorkspaceConnection.ownerRecorded(root.toFile(), directory))
                    assertFalse(Files.exists(directory.resolve("connection.json")))
                    for ((key, value) in mapOf("version" to JsonPrimitive(1), "workspaceRoot" to JsonPrimitive("/wrong"),
                        "port" to JsonPrimitive(0), "token" to JsonPrimitive("short"), "processId" to JsonPrimitive(0),
                        "incarnation" to JsonPrimitive("invalid"), "catalogDigest" to JsonPrimitive("invalid"), "hostKind" to JsonPrimitive("unknown"))) {
                        Files.writeString(directory.resolve("owner.json"), JsonObject(record + (key to value)).toString())
                        assertFailsWith<IllegalArgumentException>(key) { AgentWorkspaceConnection.open(root.toFile(), directory, allowStart = false) }
                    }
                    Files.write(directory.resolve("owner.json"), endpoint)
                    val leaseModified = Files.getLastModifiedTime(directory.resolve("owner.lock"))
                    AgentWorkspaceConnection.open(root.toFile(), directory, allowStart = false,
                        graphOwner = { error("A read-only client must not construct an owner") },
                        discover = { error("Must not probe a runtime") }).use { client ->
                        assertFalse(client.ownsService)
                    }
                    AgentWorkspaceConnection.open(root.toFile(), directory,
                        graphOwner = { error("A joining client must not construct an owner") },
                        discover = { error("A joining client must not probe a runtime") }).use { client ->
                        assertFalse(client.ownsService)
                    }
                    assertEquals(1, owners)
                    assertContentEquals(endpoint, Files.readAllBytes(directory.resolve("owner.json")))
                    assertEquals(leaseModified, Files.getLastModifiedTime(directory.resolve("owner.lock")))
                    val config = directory.resolve("harness-mcp.json")
                    if (served == null) assertFalse(Files.exists(config))
                    else assertEquals(
                        AgentWorkspaceConnection.enrichHarnessMcp(served),
                        ConductorJson.parseToJsonElement(Files.readString(config)).jsonObject.getValue("mcpServers").jsonObject.getValue("reaktor"),
                    )
                }
            }
        } finally { root.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun harnessMcpEnrichmentAttachesHelperAndBearerForLoopbackAndSkipsRemoteOrStdio() {
        val kernelDir = Files.createTempDirectory("kernel-mcp-auth-").toRealPath()
        val configFile = Files.createTempFile("harness-mcp-enriched-", ".json")
        try {
            val token = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
            val helper = kernelDir.resolve("mcp-headers")
            Files.writeString(helper, "#!/bin/sh\necho '{}'\n")
            helper.toFile().setExecutable(true)
            Files.writeString(kernelDir.resolve("mcp-token"), "$token\n")

            val raw = buildJsonObject {
                put("type", "http")
                put("url", "http://127.0.0.1:9318/mcp/workspace?seat=spawned")
            }
            val enriched = AgentWorkspaceConnection.enrichHarnessMcp(raw, kernelDir)
            assertEquals(helper.toAbsolutePath().toString(), enriched["headersHelper"]?.jsonPrimitive?.content)
            assertEquals(
                "Bearer $token",
                enriched["headers"]?.jsonObject?.get("Authorization")?.jsonPrimitive?.content,
            )

            // Verify Codex translation receives the bearer header plus Reaktor-Run env header.
            Files.writeString(configFile, buildJsonObject { putJsonObject("mcpServers") { put("reaktor", enriched) } }.toString())
            val codexArgs = dev.shibasis.reaktor.conductor.cli.codexMcpArgs(configFile.toString())
            val tomlArg = codexArgs.last()
            assertTrue(""""http_headers" = { "Authorization" = "Bearer $token" }""" in tomlArg, tomlArg)
            assertTrue(""""env_http_headers" = { "Reaktor-Run" = "REAKTOR_AGENT_RUN_ID" }""" in tomlArg, tomlArg)
            assertFalse("headersHelper" in tomlArg, tomlArg)

            // Non-loopback URLs must never receive local kernel credentials.
            val remote = buildJsonObject { put("type", "http"); put("url", "https://example.com/mcp/workspace") }
            assertEquals(remote, AgentWorkspaceConnection.enrichHarnessMcp(remote, kernelDir))

            // Stdio servers must remain untouched.
            val stdio = buildJsonObject { put("command", "/usr/local/bin/reaktor"); putJsonArray("args") { add("mcp"); add("--stdio") } }
            assertEquals(stdio, AgentWorkspaceConnection.enrichHarnessMcp(stdio, kernelDir))
        } finally {
            Files.deleteIfExists(configFile)
            kernelDir.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")).canonicalFile)
        }
    }

    @Test fun aCallWaitsAsLongAsTheWaitItAsksForWithinBounds() {
        assertEquals(java.time.Duration.ofSeconds(35), AgentWorkspaceConnection.patience(buildJsonObject { put("runId", "r") }))
        assertEquals(java.time.Duration.ofSeconds(40), AgentWorkspaceConnection.patience(buildJsonObject { put("timeoutMillis", 30000) }))
        assertEquals(java.time.Duration.ofSeconds(130), AgentWorkspaceConnection.patience(buildJsonObject {
            put("operation", "run.wait"); putJsonObject("arguments") { put("timeoutSeconds", 120) }
        }))
        assertEquals(java.time.Duration.ofMinutes(15), AgentWorkspaceConnection.patience(buildJsonObject { put("timeoutSeconds", 86400) }))
        assertEquals(java.time.Duration.ofSeconds(35), AgentWorkspaceConnection.patience(buildJsonObject { putJsonObject("timeoutSeconds") {} }))
        assertEquals(java.time.Duration.ofMinutes(2), AgentWorkspaceConnection.patience(buildJsonObject {}, java.time.Duration.ofMinutes(2)))
        assertEquals(java.time.Duration.ofMinutes(15), AgentWorkspaceConnection.patience(buildJsonObject {}, java.time.Duration.ofDays(1)))
        assertEquals(java.time.Duration.ofSeconds(35), AgentWorkspaceConnection.patience(buildJsonObject {}, java.time.Duration.ofSeconds(1)))
        assertEquals(java.time.Duration.ofSeconds(130), AgentWorkspaceConnection.patience(buildJsonObject {
            put("timeoutSeconds", 120)
        }, java.time.Duration.ofSeconds(60)))
    }

    @Test fun kernelPlanningOutlivesTheOrdinaryTransportDeadline() = runBlocking<Unit> {
        listOf(1, null).map { invocationVersion ->
            async(Dispatchers.IO) {
                fixture { root, directory, workspace, _, _ ->
                    val token = "n".repeat(32)
                    val calls = AtomicInteger()
                    val mcpCalls = AtomicInteger()
                    val tools = listOf(McpTool("kernel", "Slow planning fixture", emptyObjectSchema(), true, true) {
                        calls.incrementAndGet()
                        Thread.sleep(36_000)
                        buildJsonObject { put("status", "planned") }
                    })
                    AgentWorkspaceOperations(workspace, tools).use { operations ->
                        LoopbackMcpServer.start(0, { McpMessageHandler { mcpCalls.incrementAndGet(); operations.handle(it) } },
                            token, post = operations::post).use { server ->
                            Files.writeString(directory.resolve("owner.json"), buildJsonObject {
                                put("version", 2); put("workspaceRoot", root.toString()); put("port", server.port()); put("token", token)
                                put("processId", ProcessHandle.current().pid()); put("incarnation", "11111111-1111-1111-1111-111111111111")
                                put("catalogDigest", "a".repeat(64)); put("hostKind", "service")
                                invocationVersion?.let { put("invocationVersion", it) }
                            }.toString())
                            FileChannel.open(directory.resolve("owner.lock"), CREATE, WRITE).use { channel ->
                                channel.lock().use {
                                    AgentWorkspaceConnection.open(root.toFile(), directory, allowStart = false).use { client ->
                                        assertEquals(buildJsonObject { put("status", "planned") }, client.call("kernel"))
                                    }
                                }
                            }
                            assertEquals(1, calls.get())
                            assertEquals(if (invocationVersion == null) 1 else 0, mcpCalls.get())
                        }
                    }
                }
            }
        }.awaitAll()
    }

    @Test fun remoteTypedClientSelectsCompatibilityBridgeAndQuotesPaths() {
        val command = AgentRemoteWorkspace(AgentRemoteProfile("m1-worker", "/tmp/workspace's source", "/opt/reaktor tools/agent")).command()
        assertEquals("m1-worker", command[command.lastIndex - 1])
        assertEquals("'/opt/reaktor tools/agent' 'mcp' '--plain' '--dir' '/tmp/workspace'\"'\"'s source'", command.last())
        assertFailsWith<IllegalArgumentException> { AgentRemoteWorkspace(AgentRemoteProfile("-oProxyCommand=bad", "/tmp/root", "/bin/agent")) }
    }

    @Test fun nativeClientWorksWithoutMcpAndSharesDeduplicationWithMcp() = runBlocking {
        fixture { root, directory, workspace, operations, calls ->
            val token = "n".repeat(32)
            val mcpCalls = AtomicInteger()
            LoopbackMcpServer.start(0, { McpMessageHandler { mcpCalls.incrementAndGet(); error("MCP is unavailable") } }, token,
                post = operations::post).use { server ->
                Files.writeString(directory.resolve("owner.json"), buildJsonObject {
                    put("version", 2); put("workspaceRoot", root.toString()); put("port", server.port()); put("token", token)
                    put("processId", ProcessHandle.current().pid()); put("incarnation", "11111111-1111-1111-1111-111111111111"); put("catalogDigest", "a".repeat(64)); put("hostKind", "service"); put("invocationVersion", 1)
                }.toString())
                FileChannel.open(directory.resolve("owner.lock"), CREATE, WRITE).use { channel ->
                    channel.lock().use {
                        AgentWorkspaceConnection.open(root.toFile(), directory, allowStart = false).use { client ->
                            assertFalse(client.ownsService)
                            assertEquals(root.toString(), client.info().workspaceRoot)
                            val submitSchema = agentWorkspaceTools(workspace).single { it.name == "agent_submit" }.inputSchema
                            assertTrue("timeoutMillis" in submitSchema.getValue("properties").jsonObject)
                            val submission = AgentSubmission("same-request", RuntimeKind.Codex, "A bounded question", timeoutMillis = 30 * 60 * 1000L)
                            val submitted = client.submit(submission)
                            var run = client.get(submitted.id)
                            while (run.status == AgentRunStatus.Running) run = client.wait(run.id, run.revision)
                            assertEquals(AgentRunStatus.Completed, run.status)
                            val replay = operations.handle(buildJsonObject {
                                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                                putJsonObject("params") {
                                    put("name", "agent_submit"); put("arguments", ConductorJson.encodeToJsonElement(AgentSubmission.serializer(), submission))
                                }
                            }.toString())!!.jsonObject.getValue("result").jsonObject.getValue("structuredContent").jsonObject
                            assertEquals(run.id, replay.getValue("id").jsonPrimitive.content)
                            assertEquals(run, client.get(run.id))
                            assertEquals(1, calls.get())
                            assertEquals(0, mcpCalls.get())
                            assertEquals(1, workspace.list().size)
                        }
                    }
                }
            }
        }
    }

    @Test fun nativeBoundaryRejectsInvalidScopeVersionAuthenticationAndShapeBeforeEffects() = runBlocking {
        fixture { root, _, workspace, operations, calls ->
            val token = "n".repeat(32)
            LoopbackMcpServer.start(0, { operations }, token, post = operations::post).use { server ->
                HttpClient.newHttpClient().use { client ->
                    val body = buildJsonObject {
                        put("version", 1); put("workspaceRoot", root.toString()); put("operation", "agent_submit")
                        put("arguments", ConductorJson.encodeToJsonElement(AgentSubmission.serializer(), AgentSubmission("invalid", RuntimeKind.Codex, "Must not run")))
                    }
                    fun send(value: String, credential: String = token): Int = client.send(
                        HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port()}/operations"))
                            .header("Authorization", "Bearer $credential").POST(HttpRequest.BodyPublishers.ofString(value)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()
                    assertEquals(401, send(body.toString(), "wrong"))
                    for ((key, value) in mapOf("workspaceRoot" to JsonPrimitive("/another/workspace"), "version" to JsonPrimitive(2),
                        "arguments" to JsonArray(emptyList()), "unexpected" to JsonPrimitive(true))) {
                        assertEquals(400, send(JsonObject(body + (key to value)).toString()), key)
                    }
                    assertEquals(400, send("[]"))
                    assertEquals(413, send("x".repeat(1_048_577)))
                    assertEquals(0, calls.get())
                    assertTrue(workspace.list().isEmpty())
                }
            }
        }
    }

    @Test fun legacyOwnerUsesMcpAndUnsupportedNativeVersionDoesNotFallBack() = runBlocking {
        fixture { root, directory, _, operations, _ ->
            val token = "n".repeat(32)
            val mcpCalls = AtomicInteger()
            LoopbackMcpServer.start(0, { McpMessageHandler { mcpCalls.incrementAndGet(); operations.handle(it) } }, token).use { server ->
                fun discovery(invocationVersion: Int? = null) = Files.writeString(directory.resolve("owner.json"), buildJsonObject {
                    put("version", 2); put("workspaceRoot", root.toString()); put("port", server.port()); put("token", token)
                    put("processId", ProcessHandle.current().pid()); put("incarnation", "11111111-1111-1111-1111-111111111111"); put("catalogDigest", "a".repeat(64)); put("hostKind", "service")
                    invocationVersion?.let { put("invocationVersion", it) }
                }.toString())
                discovery()
                FileChannel.open(directory.resolve("owner.lock"), CREATE, WRITE).use { channel ->
                    channel.lock().use {
                        AgentWorkspaceConnection.open(root.toFile(), directory, allowStart = false).use { client ->
                            assertEquals(root.toString(), client.info().workspaceRoot)
                            assertEquals(1, mcpCalls.get())
                            discovery(2)
                            assertFailsWith<IllegalStateException> { client.info() }
                            assertEquals(1, mcpCalls.get())
                        }
                    }
                }
            }
        }
    }

    @Test fun rawResultContentErrorsAndOwnerShutdownArePreserved() = runBlocking {
        fixture { root, _, workspace, _, _ ->
            val content = buildJsonArray { addJsonObject { put("type", "image"); put("mimeType", "image/png"); put("data", "fixture") } }
            val data = buildJsonObject { put("artifact", "retained-image") }
            val tools = listOf(
                McpTool("rich_result", "Rich result fixture", emptyObjectSchema(), true, true, raw = true) {
                    buildJsonObject { put("structuredContent", data); put("content", content); put("isError", true) }
                },
                McpTool("failed_result", "Failure fixture", emptyObjectSchema(), true, true) { error("Fixture failure") },
            )
            AgentWorkspaceOperations(workspace, tools).use { operations ->
                val native = operations.post("/operations", buildJsonObject {
                    put("version", 1); put("workspaceRoot", root.toString()); put("operation", "rich_result"); put("arguments", buildJsonObject {})
                }.toString())!!.body!!.jsonObject
                fun mcp(name: String) = operations.handle(buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                    putJsonObject("params") { put("name", name); put("arguments", buildJsonObject {}) }
                }.toString())!!.jsonObject
                val projected = mcp("rich_result").getValue("result").jsonObject
                assertEquals(data, native["data"])
                assertEquals(data, projected["structuredContent"])
                assertEquals(content, native["content"])
                assertEquals(content, projected["content"])
                assertEquals(JsonPrimitive(true), native["isError"])
                assertEquals(JsonPrimitive(true), projected["isError"])
                assertEquals(JsonPrimitive(true), mcp("failed_result").getValue("result").jsonObject["isError"])
                assertEquals(JsonPrimitive(-32602), mcp("unknown").getValue("error").jsonObject["code"])
                operations.close()
                assertFailsWith<IllegalStateException> { mcp("rich_result") }
            }
        }
    }

    private suspend fun fixture(block: suspend (java.nio.file.Path, java.nio.file.Path, AgentWorkspace, AgentWorkspaceOperations, AtomicInteger) -> Unit) {
        val root = Files.createTempDirectory("native-workspace-root").toRealPath()
        val directory = Files.createTempDirectory("native-workspace-state").toRealPath()
        val calls = AtomicInteger()
        try {
            AgentWorkspace(root.toFile(), directory, mapOf(RuntimeKind.Codex to EchoRuntime(RuntimeKind.Codex) {
                calls.incrementAndGet(); "Recorded answer"
            }), discover = { ProviderCapability(it) }).use { workspace ->
                AgentWorkspaceOperations(workspace, agentWorkspaceTools(workspace)).use { operations ->
                    block(root, directory, workspace, operations, calls)
                }
            }
        } finally {
            root.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
            directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        }
    }
}
