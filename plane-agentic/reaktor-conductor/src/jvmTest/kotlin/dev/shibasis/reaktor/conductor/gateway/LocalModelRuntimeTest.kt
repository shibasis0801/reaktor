package dev.shibasis.reaktor.conductor.gateway

import com.sun.net.httpserver.HttpServer
import dev.shibasis.reaktor.conductor.ActivityKind
import dev.shibasis.reaktor.conductor.ActivityStatus
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.Entitlement
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalModelRuntimeTest {
    private lateinit var server: HttpServer
    private lateinit var root: File
    private val bodies = mutableListOf<String>()
    private val authorizations = mutableListOf<String?>()
    private var models = """{"object":"list","data":[{"id":"qwen3.6:35b-a3b","object":"model"},{"id":"qwen3.8:27b-mlx","object":"model"}]}"""
    private var replies: List<String> = emptyList()
    private var loaded = """{"models":[]}"""
    private var props: String? = null
    private var loras: String = "[]"
    private var lastLoraPost: String? = null

    @BeforeTest fun serve() {
        root = Files.createTempDirectory("local-workspace").toFile()
        File(root, "modules/Tabs.kt").apply { parentFile.mkdirs() }.writeText("class Tabs\nfun draft() = 1\n")
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("authorization")
            val bytes = models.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/lora-adapters") { exchange ->
            if (exchange.requestMethod == "POST") {
                lastLoraPost = exchange.requestBody.readBytes().decodeToString()
                val ok = """{"status":"ok"}""".toByteArray()
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.use { it.write(ok) }
            } else {
                val bytes = loras.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.createContext("/props") { exchange ->
            val payload = props
            if (payload == null) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            } else {
                val bytes = payload.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.createContext("/api/ps") { exchange ->
            val bytes = loaded.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/chat/completions") { exchange ->
            bodies += exchange.requestBody.readBytes().decodeToString()
            authorizations += exchange.requestHeaders.getFirst("authorization")
            val bytes = replies[bodies.size - 1].toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest fun stop() {
        server.stop(0)
        root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
    }

    private val local get() = LocalModelServer(URI("http://127.0.0.1:${server.address.port}"))

    private fun request(model: String? = null) = AgentRequest(
        agent = AgentSpec(AgentId("scout"), "Scout", RuntimeKind.Local, "Find where things live.", model = model),
        prompt = "Where are drafts kept?",
        workingDirectory = root.path,
    )

    @Test fun aLocalModelReadsTheWorkspaceThroughTheSharedToolsAndAnswersOnTheFirstServedModel() = runBlocking {
        replies = listOf(
            """{"choices":[{"message":{"role":"assistant","content":"","reasoning":"Tabs.kt first.","tool_calls":[{"id":"call_a","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"modules/Tabs.kt\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":200,"completion_tokens":20}}""",
            """{"choices":[{"message":{"role":"assistant","content":"Drafts live in modules/Tabs.kt line 2."},"finish_reason":"stop"}],"usage":{"prompt_tokens":400,"completion_tokens":30}}""",
        )
        val events = LocalModelRuntime({ local }).run(request()).toList()

        assertEquals(listOf("Started", "Reasoning", "ToolUse", "Activity", "Activity", "Delta", "Finished"), events.map { it::class.simpleName })
        val started = events[3] as AgentEvent.Activity
        val finished = events[4] as AgentEvent.Activity
        assertEquals(listOf("call_a", "call_a"), listOf(started.item.id, finished.item.id))
        assertEquals(listOf(ActivityStatus.Started, ActivityStatus.Completed), listOf(started.item.status, finished.item.status))
        assertEquals(ActivityKind.Tool, finished.item.kind)
        assertTrue("\"path\":\"modules/Tabs.kt\"" in started.item.input.orEmpty())
        assertTrue("fun draft() = 1" in finished.item.output.orEmpty())
        val outcome = (events.last() as AgentEvent.Finished).outcome
        assertTrue(outcome.ok)
        assertEquals("Drafts live in modules/Tabs.kt line 2.", outcome.text)
        assertEquals(600L, outcome.usage?.inputTokens)
        assertEquals(50L, outcome.usage?.outputTokens)
        assertEquals("qwen3.6:35b-a3b", outcome.attributes["model"])
        assertEquals("Local server ${local.base}", outcome.attributes["route"])
        assertTrue("\"model\":\"qwen3.6:35b-a3b\"" in bodies[0])
        assertTrue("2\\tfun draft() = 1" in bodies[1])
        assertTrue("\"tool_call_id\":\"call_a\"" in bodies[1])
    }

    @Test fun aConversationThatWouldOutgrowTheLoadedContextStopsBeforeTheServerTruncatesIt() = runBlocking {
        File(root, "modules/Big.kt").writeText((1..400).joinToString("\n") { "val line$it = \"${"x".repeat(60)}\"" })
        loaded = """{"models":[{"name":"qwen3.6:35b-a3b","model":"qwen3.6:35b-a3b","context_length":4096}]}"""
        replies = listOf(
            """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_a","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"modules/Big.kt\",\"limit\":600}"}}]}}],"usage":{"prompt_tokens":900,"completion_tokens":20}}""",
            """{"choices":[{"message":{"role":"assistant","content":"Never sent."}}],"usage":{}}""",
        )
        val outcome = (LocalModelRuntime({ local }).run(request()).toList().last() as AgentEvent.Finished).outcome
        assertEquals(false, outcome.ok)
        assertTrue(outcome.failure.orEmpty().startsWith("Stopped before the conversation outgrew qwen3.6:35b-a3b's 4096-token context"), outcome.failure)
        assertEquals(1, bodies.size)
    }

    @Test fun aKeyFromTheEnvironmentIsSentAsABearerTokenAndNoKeyMeansNoHeader() = runBlocking {
        replies = listOf("""{"choices":[{"message":{"role":"assistant","content":"Done."}}],"usage":{}}""", """{"choices":[{"message":{"role":"assistant","content":"Done."}}],"usage":{}}""")
        val keyed = LocalModelServer.fromEnvironment(mapOf("REAKTOR_LOCAL_MODEL_URL" to local.base.toString(), "REAKTOR_LOCAL_MODEL_KEY" to " fixture-key "))
        assertTrue((LocalModelRuntime({ keyed }).run(request()).toList().last() as AgentEvent.Finished).outcome.ok)
        assertEquals<List<String?>>(listOf("Bearer fixture-key", "Bearer fixture-key"), authorizations)
        authorizations.clear()
        assertTrue((LocalModelRuntime({ local }).run(request()).toList().last() as AgentEvent.Finished).outcome.ok)
        assertEquals<List<String?>>(listOf(null, null), authorizations)
    }

    @Test fun plainHttpOffThisMachineIsNamedInTheCapability() {
        assertEquals(false, local.exposed)
        assertEquals(false, LocalModelServer(URI("https://models.example")).exposed)
        val remote = LocalModelServer(URI("http://192.0.2.1:1"))
        assertTrue(remote.exposed)
        assertTrue(remote.capability().notes.any { it.startsWith("Repository text goes to 192.0.2.1 over unencrypted HTTP") })
    }

    @Test fun aNamedModelIsUsedAsIs() = runBlocking {
        replies = listOf("""{"choices":[{"message":{"role":"assistant","content":"Done."}}],"usage":{}}""")
        val outcome = (LocalModelRuntime({ local }).run(request("qwen3.8:27b-mlx")).toList().last() as AgentEvent.Finished).outcome
        assertTrue(outcome.ok)
        assertTrue("\"model\":\"qwen3.8:27b-mlx\"" in bodies[0])
    }

    @Test fun aServerWithNoModelsOrNoServerAtAllFailsWithWhatToDo() = runBlocking {
        models = """{"object":"list","data":[]}"""
        val empty = (LocalModelRuntime({ local }).run(request()).toList().last() as AgentEvent.Finished).outcome
        assertEquals("The local model server at ${local.base} serves no models. Load or pull a model into it.", empty.failure)
        val gone = LocalModelServer(URI("http://127.0.0.1:1"))
        val absent = (LocalModelRuntime({ gone }).run(request()).toList().last() as AgentEvent.Finished).outcome
        assertEquals("No local model server answered at http://127.0.0.1:1. Start an OpenAI-compatible model server such as Ollama, " +
            "LM Studio or llama.cpp, or set REAKTOR_LOCAL_MODEL_URL to where it listens.", absent.failure)
        assertEquals(null, gone.capability().defaultModel)
        assertTrue(gone.capability().notes.single().startsWith("No local model server answered"))
    }

    @Test fun theCapabilityListsTheServedModelsAndSpendsTheLocalPool() {
        val capability = local.capability()
        assertEquals(listOf("qwen3.6:35b-a3b", "qwen3.8:27b-mlx"), capability.models.map { it.id })
        assertEquals("qwen3.6:35b-a3b", capability.defaultModel)
        assertEquals(listOf(Entitlement.LocalModel), capability.entitlements.map { it.entitlement })
    }

    @Test fun theReaktorSettingNamesAnyServerAndOllamaHostIsTheFallback() {
        assertEquals(URI("http://127.0.0.1:1234"), LocalModelServer.address("http://127.0.0.1:1234", "0.0.0.0:9999"))
        assertEquals(URI("http://studio.local:8080"), LocalModelServer.address("studio.local:8080"))
        assertEquals(URI("https://models.example"), LocalModelServer.address("https://models.example/v1"))
        assertEquals(URI("http://127.0.0.1:9999"), LocalModelServer.address("  ", "0.0.0.0:9999"))
        assertEquals(URI("http://127.0.0.1:1234"), LocalModelServer.fromEnvironment(mapOf("REAKTOR_LOCAL_MODEL_URL" to "127.0.0.1:1234", "OLLAMA_HOST" to "x:1")).base)
        assertEquals(URI("http://127.0.0.1:11434"), LocalModelServer.fromEnvironment(emptyMap()).base)
    }

    @Test fun theAddressFollowsOllamaHost() {
        assertEquals(URI("http://127.0.0.1:11434"), LocalModelServer.address(null, null))
        assertEquals(URI("http://127.0.0.1:11434"), LocalModelServer.address(null, "0.0.0.0"))
        assertEquals(URI("http://127.0.0.1:8080"), LocalModelServer.address(null, "0.0.0.0:8080"))
        assertEquals(URI("http://studio.local:11434"), LocalModelServer.address(null, "http://studio.local"))
        assertEquals(URI("https://models.example:443"), LocalModelServer.address(null, "https://models.example:443"))
    }

    @Test fun windowReadsLlamaServerModelsMetaAndPropsFallback() {
        models = """{"object":"list","data":[{"id":"qwen4-35b-a3b","object":"model","meta":{"n_ctx":131072}}]}"""
        assertEquals(131072, local.window("qwen4-35b-a3b"))

        models = """{"object":"list","data":[{"id":"qwen4-35b-a3b","object":"model"}]}"""
        props = """{"default_generation_settings":{"n_ctx":98304}}"""
        assertEquals(98304, local.window("qwen4-35b-a3b"))
    }

    @Test fun preservesReasoningContentTracksUsageDetailsAndContinuesUnfinishedNarration() = runBlocking {
        replies = listOf(
            """{"choices":[{"message":{"role":"assistant","content":"","reasoning_content":"Check Tabs.kt first.","tool_calls":[{"id":"call_a","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"modules/Tabs.kt\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":300,"completion_tokens":40,"prompt_tokens_details":{"cached_tokens":200},"completion_tokens_details":{"reasoning_tokens":25}}}""",
            """{"choices":[{"message":{"role":"assistant","content":"Now let me inspect the supporting types to ground every finding."},"finish_reason":"stop"}],"usage":{"prompt_tokens":500,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":450}}}""",
            """{"choices":[{"message":{"role":"assistant","content":"Confirmed in modules/Tabs.kt line 2."},"finish_reason":"stop"}],"usage":{"prompt_tokens":540,"completion_tokens":15,"prompt_tokens_details":{"cached_tokens":500},"completion_tokens_details":{"reasoning_tokens":5}}}""",
        )
        val outcome = (LocalModelRuntime({ local }).run(request()).toList().last() as AgentEvent.Finished).outcome
        assertTrue(outcome.ok)
        assertEquals("Confirmed in modules/Tabs.kt line 2.", outcome.text)
        assertTrue("\"reasoning_content\":\"Check Tabs.kt first.\"" in bodies[1])
        assertEquals(1150L, outcome.usage?.cachedInputTokens)
        assertEquals(30L, outcome.usage?.reasoningOutputTokens)
        assertEquals(3, bodies.size)
    }

    @Test fun listsAndUpdatesLlamaServerLoraAdapters() {
        loras = """[{"id":0,"path":"/loras/domain-a.gguf","scale":0.0},{"id":1,"path":"/loras/domain-b.gguf","scale":0.5}]"""
        val listed = local.loraAdapters()
        assertEquals(listOf(LocalLoraAdapter(0, "/loras/domain-a.gguf", 0f), LocalLoraAdapter(1, "/loras/domain-b.gguf", 0.5f)), listed)
        local.setLoraAdapters(mapOf(0 to 0.85f, 1 to 0f))
        assertTrue(lastLoraPost.orEmpty().contains("\"id\":0"))
        assertTrue(lastLoraPost.orEmpty().contains("0.85"))
    }
}
