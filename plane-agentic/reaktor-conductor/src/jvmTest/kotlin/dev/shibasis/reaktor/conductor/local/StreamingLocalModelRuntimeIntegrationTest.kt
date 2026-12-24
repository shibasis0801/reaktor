package dev.shibasis.reaktor.conductor.local

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.shibasis.reaktor.conductor.ActivityKind
import dev.shibasis.reaktor.conductor.ActivityStatus
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.Conductor
import dev.shibasis.reaktor.conductor.Protocol
import dev.shibasis.reaktor.conductor.ReasoningFidelity
import dev.shibasis.reaktor.conductor.Rosters
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.ThreadDocument
import dev.shibasis.reaktor.conductor.ThreadId
import dev.shibasis.reaktor.conductor.local.catalog.DbCatalogStore
import dev.shibasis.reaktor.conductor.local.catalog.EndpointKind
import dev.shibasis.reaktor.conductor.local.catalog.ModelOrigin
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.db.core.TimestampProvider
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class StreamingLocalModelRuntimeIntegrationTest {
    private lateinit var server: HttpServer
    private lateinit var workspace: File
    private val modelsProbedCount = AtomicInteger(0)
    private val chatBodies = mutableListOf<String>()
    private val authHeaders = mutableListOf<String?>()
    private var modelsPayload: String =
        """{"object":"list","data":[{"id":"qwen4-35b-a3b-mlx","owned_by":"mlx-community","max_model_len":65536}]}"""
    private var tagsPayload: String? = null
    private var psPayload: String? = null
    private var propsPayload: String? = null
    private var chatResponses: List<MockReply> = emptyList()

    private data class MockReply(
        val contentType: String,
        val chunks: List<String>,
        val statusCode: Int = 200,
    )

    @BeforeTest
    fun startMockServer() {
        workspace = Files.createTempDirectory("local-streaming-workspace").toFile()
        File(workspace, "src/Auth.kt").apply { parentFile.mkdirs() }
            .writeText("package demo\nfun verifyToken(token: String): Boolean = token.startsWith(\"ok_\")\n")
        File(workspace, "src/Routes.kt").writeText("package demo\nval routePath = \"/v1/health\"\n")

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            modelsProbedCount.incrementAndGet()
            authHeaders += exchange.requestHeaders.getFirst("authorization")
            sendJson(exchange, 200, modelsPayload)
        }
        server.createContext("/api/tags") { exchange ->
            tagsPayload?.let { sendJson(exchange, 200, it) } ?: sendEmpty(exchange, 404)
        }
        server.createContext("/api/ps") { exchange ->
            psPayload?.let { sendJson(exchange, 200, it) } ?: sendEmpty(exchange, 404)
        }
        server.createContext("/props") { exchange ->
            propsPayload?.let { sendJson(exchange, 200, it) } ?: sendEmpty(exchange, 404)
        }
        server.createContext("/v1/chat/completions") { exchange ->
            authHeaders += exchange.requestHeaders.getFirst("authorization")
            chatBodies += exchange.requestBody.readBytes().decodeToString()
            val reply = chatResponses[chatBodies.size - 1]
            sendReply(exchange, reply)
        }
        server.start()
    }

    @AfterTest
    fun stopMockServer() {
        server.stop(0)
        workspace.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
    }

    private fun endpoint(apiKey: String? = null): EndpointConfig = EndpointConfig(
        baseUrl = "http://127.0.0.1:${server.address.port}",
        apiKey = apiKey,
    )

    @Test
    fun discoversModelsDynamicallyCachesInReaktorDbAndExecutesStreamingToolTurn() = runBlocking {
        withTimeout(30.seconds) {
            var now = 10_000L
        val db = MemoryObjectDatabase(
            timestampProvider = object : TimestampProvider {
                override fun getTimestamp(): Long = now
            },
        )
        val runtime = StreamingModelRuntime.withDatabase(
            database = db,
            endpointProvider = { endpoint(apiKey = "local-secret") },
            ttl = 5.minutes,
            clock = { now },
        )

            val turn1Reason = """data: {"model":"qwen4-35b-a3b-mlx","choices":[{"delta":""" +
                """{"reasoning_content":"Inspect src/Auth.kt first."}}]}"""
            val turn1CallPart1 = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,""" +
                """"id":"call_read_1","type":"function","function":{"name":"read_file","arguments":"{\"pa"}}]}}]}"""
            val turn1CallPart2 = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,""" +
                """"function":{"arguments":"th\":\"src/Auth.kt\"}"}}]}}]}"""
            val turn1Finish = """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],""" +
                """"usage":{"prompt_tokens":180,"completion_tokens":24,""" +
                """"completion_tokens_details":{"reasoning_tokens":10}}}"""
            val turn2End = """data: {"choices":[{"delta":{"content":"ok_ in src/Auth.kt:2."},""" +
                """"finish_reason":"stop"}],"usage":{"prompt_tokens":310,"completion_tokens":18,""" +
                """"prompt_tokens_details":{"cached_tokens":150}}}"""
            val turn3Done = """data: {"choices":[{"delta":{"content":"Cached probe hit works."},""" +
                """"finish_reason":"stop"}],"usage":{"prompt_tokens":90,"completion_tokens":8}}"""
            chatResponses = listOf(
                sseReply(turn1Reason, turn1CallPart1, turn1CallPart2, turn1Finish, "data: [DONE]"),
                sseReply(
                    """data: {"choices":[{"delta":{"content":"verifyToken "}}]}""",
                    """data: {"choices":[{"delta":{"content":"checks prefix "}}]}""",
                    turn2End,
                    "data: [DONE]",
                ),
                sseReply(turn3Done, "data: [DONE]"),
            )

        val request = AgentRequest(
            agent = Rosters.localScout(),
            prompt = "How does verifyToken validate input?",
            workingDirectory = workspace.path,
        )
        val events = runtime.run(request).toList()

        assertEquals(1, modelsProbedCount.get())
        val deltas = events.filterIsInstance<AgentEvent.Delta>().map { it.text }
        assertEquals(listOf("verifyToken ", "checks prefix ", "ok_ in src/Auth.kt:2."), deltas)

        val reasoning = events.filterIsInstance<AgentEvent.Reasoning>()
        assertEquals(1, reasoning.size)
        assertEquals("Inspect src/Auth.kt first.", reasoning.single().text)
        assertEquals(ReasoningFidelity.Thinking, reasoning.single().fidelity)

        val toolUse = events.filterIsInstance<AgentEvent.ToolUse>().single()
        assertEquals("read_file", toolUse.tool)
        assertEquals("src/Auth.kt", toolUse.detail)

        val activities = events.filterIsInstance<AgentEvent.Activity>()
        assertEquals(2, activities.size)
        assertEquals(ActivityKind.Tool, activities[0].item.kind)
        assertEquals(ActivityStatus.Started, activities[0].item.status)
        assertEquals(ActivityStatus.Completed, activities[1].item.status)
        assertTrue("token.startsWith(\"ok_\")" in activities[1].item.output.orEmpty())

        val outcome = events.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertTrue(outcome.ok)
        assertEquals("verifyToken checks prefix ok_ in src/Auth.kt:2.", outcome.text)
        assertEquals("qwen4-35b-a3b-mlx", outcome.attributes["model"])
        assertEquals("true", outcome.attributes["streaming"])
        assertEquals(EndpointKind.Mlx.name, outcome.attributes["endpointKind"])
        assertEquals(ModelOrigin.Probed.name, outcome.attributes["catalogOrigin"])
        assertEquals(490L, outcome.usage?.inputTokens)
        assertEquals(42L, outcome.usage?.outputTokens)
        assertEquals(150L, outcome.usage?.cachedInputTokens)
        assertEquals(10L, outcome.usage?.reasoningOutputTokens)

        assertTrue("\"stream\":true" in chatBodies[0])
        assertTrue("\"model\":\"qwen4-35b-a3b-mlx\"" in chatBodies[0])
        assertTrue("\"tool_call_id\":\"call_read_1\"" in chatBodies[1])
        assertTrue("\"reasoning_content\":\"Inspect src/Auth.kt first.\"" in chatBodies[1])
        assertTrue(authHeaders.all { it == "Bearer local-secret" })

        now += 60_000L
        val secondOutcome = runtime.run(request).toList().filterIsInstance<AgentEvent.Finished>().single().outcome
        assertTrue(secondOutcome.ok)
        assertEquals(1, modelsProbedCount.get())
        assertEquals(ModelOrigin.Cached.name, secondOutcome.attributes["catalogOrigin"])
        assertEquals("Cached probe hit works.", secondOutcome.text)
        }
    }

    @Test
    fun executesParallelStreamedToolCallsThroughConductorAskProtocol() = runBlocking {
        withTimeout(30.seconds) {
            modelsPayload = """{"object":"list","data":[{"id":"qwen3-coder:32b","owned_by":"library"}]}"""
        tagsPayload = """{"models":[{"name":"qwen3-coder:32b","model":"qwen3-coder:32b"}]}"""
        psPayload = """{"models":[{"name":"qwen3-coder:32b","context_length":32768}]}"""
            val parallelCalls = """data: {"choices":[{"delta":{"tool_calls":[""" +
                """{"index":0,"id":"call_list","type":"function","function":{"name":"list",""" +
                """"arguments":"{\"path\":\"src\"}"}},""" +
                """{"index":1,"id":"call_read","type":"function","function":{"name":"read_file",""" +
                """"arguments":"{\"path\":\"src/Routes.kt\"}"}}]},"finish_reason":"tool_calls"}]}"""
            val parallelAnswer = """data: {"choices":[{"delta":{"content":""" +
                """"Routes defines /v1/health in src/Routes.kt."},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":150,"completion_tokens":12}}"""
            chatResponses = listOf(
                sseReply(parallelCalls, "data: [DONE]"),
                sseReply(parallelAnswer, "data: [DONE]"),
            )

        val dbFile = Files.createTempDirectory("conductor-local-sqlite").resolve("models.db")
        try {
            DbCatalogStore.sqlite(dbFile).use { handle ->
                val runtime = StreamingModelRuntime.withDatabase(
                    database = handle.store.database,
                    endpointProvider = { endpoint() },
                )
                val scout = Rosters.localScout()
                val conductor = Conductor(mapOf(RuntimeKind.Local to runtime))
                val thread = ThreadDocument(
                    id = ThreadId("t-local"),
                    title = "Local check",
                    participants = listOf(scout),
                )
                val result = conductor.run(
                    thread = thread,
                    prompt = "List src and report the health route.",
                    protocol = Protocol.Ask(scout.id),
                    workingDirectory = workspace.path,
                )
                val answer = result.answer
                assertTrue(answer != null)
                assertEquals("Routes defines /v1/health in src/Routes.kt.", answer.text)
                assertEquals(EndpointKind.Ollama.name, answer.attributes["endpointKind"])
                assertTrue("Auth.kt" in chatBodies[1] && "Routes.kt" in chatBodies[1])
                assertTrue("/v1/health" in chatBodies[1])
            }
        } finally {
            dbFile.parent.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
        }
    }

    @Test
    fun handlesNonStreamingJsonFallbackPathTraversalRefusalAndContextGuard() = runBlocking {
        withTimeout(30.seconds) {
            val largeLines = (1..300).joinToString("\n") { "val item$it = \"${"z".repeat(60)}\"" }
            File(workspace, "src/Large.kt").writeText(largeLines)
            modelsPayload = """{"object":"list","data":[{"id":"llama-local",""" +
                """"owned_by":"llamacpp","meta":{"n_ctx":4096}}]}"""
            propsPayload = """{"default_generation_settings":{"n_ctx":4096}}"""

            val escapeReply = """{"choices":[{"message":{"role":"assistant","content":"",""" +
                """"tool_calls":[{"id":"call_escape","type":"function","function":{"name":"read_file",""" +
                """"arguments":"{\"path\":\"../outside.txt\"}"}}]},"finish_reason":"tool_calls"}],""" +
                """"usage":{"prompt_tokens":100,"completion_tokens":12}}"""
            val ackReply = """{"choices":[{"message":{"role":"assistant",""" +
                """"content":"Refusal acknowledged."},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":130,"completion_tokens":6}}"""
            val bigReadSse = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_big",""" +
                """"type":"function","function":{"name":"read_file","arguments":""" +
                """"{\"path\":\"src/Large.kt\",\"limit\":400}"}}]},"finish_reason":"tool_calls"}],""" +
                """"usage":{"prompt_tokens":800,"completion_tokens":15}}"""
            chatResponses = listOf(
                MockReply(contentType = "application/json", chunks = listOf(escapeReply)),
                MockReply(contentType = "application/json", chunks = listOf(ackReply)),
                sseReply(bigReadSse, "data: [DONE]"),
            )

        val runtime = StreamingModelRuntime(endpointProvider = { endpoint() })
        val request = AgentRequest(
            agent = AgentSpec(AgentId("scout"), "Scout", RuntimeKind.Local, "Stay confined."),
            prompt = "Check files.",
            workingDirectory = workspace.path,
        )

        val firstEvents = runtime.run(request).toList()
        val toolActivity = firstEvents.filterIsInstance<AgentEvent.Activity>().last()
        assertEquals(ActivityStatus.Failed, toolActivity.item.status)
        assertTrue("outside the workspace" in toolActivity.item.output.orEmpty())
        val firstOutcome = firstEvents.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertTrue(firstOutcome.ok)
        assertEquals("Refusal acknowledged.", firstOutcome.text)

        val overflowOutcome = runtime.run(request).toList().filterIsInstance<AgentEvent.Finished>().single().outcome
        assertFalse(overflowOutcome.ok)
        assertTrue(overflowOutcome.failure.orEmpty().contains("4096-token context"), overflowOutcome.failure)
        }
    }

    private fun sseReply(vararg lines: String): MockReply = MockReply(
        contentType = "text/event-stream; charset=utf-8",
        chunks = lines.map { "$it\n\n" },
    )

    private fun sendJson(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendEmpty(exchange: HttpExchange, code: Int) {
        exchange.sendResponseHeaders(code, -1)
        exchange.close()
    }

    private fun sendReply(exchange: HttpExchange, reply: MockReply) {
        exchange.responseHeaders.add("Content-Type", reply.contentType)
        if (reply.contentType.startsWith("text/event-stream")) {
            exchange.sendResponseHeaders(reply.statusCode, 0L)
            exchange.responseBody.use { out ->
                reply.chunks.forEach { chunk ->
                    out.write(chunk.toByteArray())
                    out.flush()
                }
            }
        } else {
            val payload = reply.chunks.joinToString("").toByteArray()
            exchange.sendResponseHeaders(reply.statusCode, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
    }
}
