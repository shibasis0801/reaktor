package dev.shibasis.reaktor.conductor.local.catalog

import com.sun.net.httpserver.HttpServer
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.local.EndpointConfig
import dev.shibasis.reaktor.db.DatabaseEvent
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DbCatalogStoreAndProbeTest {
    private lateinit var tempDir: File
    private var activeServer: HttpServer? = null

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("local-catalog-db-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        activeServer?.stop(0)
        activeServer = null
        tempDir.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
    }

    @Test
    fun dbCatalogStorePersistsAcrossSqliteReopenAndExpiresAfterTtl() = runBlocking {
        withTimeout(15.seconds) {
            var now = 10_000L
            val dbFile = tempDir.toPath().resolve("catalog.db")
            val snapshot = CatalogSnapshot(
                runtime = RuntimeKind.Local,
                endpoint = "http://127.0.0.1:11434",
                endpointKind = EndpointKind.Ollama,
                models = listOf(
                    ProbedModel(
                        id = "qwen3-coder:32b",
                        displayName = "qwen3-coder:32b",
                        runtime = RuntimeKind.Local,
                        contextWindow = 65_536,
                        endpointKind = EndpointKind.Ollama,
                        origin = ModelOrigin.Probed,
                        metadata = mapOf("family" to "qwen3", "quantization" to "Q4_K_M"),
                    ),
                ),
                defaultModelId = "qwen3-coder:32b",
                probedAtMillis = now,
                origin = ModelOrigin.Probed,
            )

            DbCatalogStore.sqlite(dbFile, ttl = 30.seconds, now = { now }).use { handle ->
                handle.store.write(RuntimeModelCatalog.cacheKey(RuntimeKind.Local), snapshot)
            }

            DbCatalogStore.sqlite(dbFile, ttl = 30.seconds, now = { now }).use { reopened ->
                val loaded = reopened.store.read(RuntimeModelCatalog.cacheKey(RuntimeKind.Local))
                assertNotNull(loaded)
                assertEquals("qwen3-coder:32b", loaded.resolvedDefaultModelId)
                assertEquals(65_536, loaded.models.single().contextWindow)
                assertEquals("Q4_K_M", loaded.models.single().metadata["quantization"])

                now += 31_000L
                assertNull(reopened.store.read(RuntimeModelCatalog.cacheKey(RuntimeKind.Local)))
            }
        }
    }

    @Test
    fun inMemoryDbCatalogStoreEmitsReaktorDbEvents() = runBlocking {
        withTimeout(10.seconds) {
            val store = DbCatalogStore.inMemory(ttl = 60.seconds)
            val firstEvent = async(start = CoroutineStart.UNDISPATCHED) { store.changes.first() }
            val snapshot = FallbackModels.forRuntime(RuntimeKind.Local).copy(
                origin = ModelOrigin.Probed,
                probedAtMillis = 1_000L,
            )
            store.write(RuntimeModelCatalog.cacheKey(RuntimeKind.Local), snapshot)
            val event = firstEvent.await()
            assertTrue(event is DatabaseEvent.Put<*>)
        }
    }

    @Test
    fun endpointProbeDiscoversOllamaLlamaCppAndMlxServersDynamically() = runBlocking {
        withTimeout(15.seconds) {
            val ollamaTags = """{"models":[{"name":"qwen3:32b","model":"qwen3:32b",""" +
                """"details":{"family":"qwen3","parameter_size":"32B","quantization_level":"Q4_K_M"}}]}"""
            val ollamaPort = startServer(
                modelsJson = """{"object":"list","data":[{"id":"qwen3:32b","owned_by":"library"}]}""",
                tagsJson = ollamaTags,
                psJson = """{"models":[{"name":"qwen3:32b","model":"qwen3:32b","context_length":65536}]}""",
            )
            val ollamaSnapshot = EndpointProbe(
                endpointProvider = { EndpointConfig("http://127.0.0.1:$ollamaPort") },
                clock = { 100L },
            ).probe(RuntimeKind.Local)
            assertNotNull(ollamaSnapshot)
            assertEquals(EndpointKind.Ollama, ollamaSnapshot.endpointKind)
            assertEquals("qwen3:32b", ollamaSnapshot.resolvedDefaultModelId)
            assertEquals(65_536, ollamaSnapshot.models.single().contextWindow)
            assertEquals("32B", ollamaSnapshot.models.single().metadata["parameterSize"])

            activeServer?.stop(0)
            val llamaModels = """{"object":"list","data":[{"id":"qwen4-35b-a3b",""" +
                """"owned_by":"llamacpp","meta":{"n_ctx":131072}}]}"""
            val llamaProps = """{"default_generation_settings":{"n_ctx":98304},""" +
                """"chat_template_caps":{"supports_tools":true}}"""
            val llamaPort = startServer(
                modelsJson = llamaModels,
                propsJson = llamaProps,
            )
            val llamaSnapshot = EndpointProbe(
                endpointProvider = { EndpointConfig("http://127.0.0.1:$llamaPort") },
                clock = { 200L },
            ).probe(RuntimeKind.Local)
            assertNotNull(llamaSnapshot)
            assertEquals(EndpointKind.LlamaCpp, llamaSnapshot.endpointKind)
            assertEquals(131_072, llamaSnapshot.models.single().contextWindow)
            assertTrue(llamaSnapshot.models.single().capabilities.tools)

            activeServer?.stop(0)
            val mlxModels = """{"object":"list","data":[{"id":"mlx-community/Qwen3-32B-4bit",""" +
                """"owned_by":"mlx-community","max_model_len":32768}]}"""
            val mlxPort = startServer(
                modelsJson = mlxModels,
                serverHeader = "mlx-lm-server",
            )
            val mlxSnapshot = EndpointProbe(
                endpointProvider = { EndpointConfig("http://127.0.0.1:$mlxPort") },
                clock = { 300L },
            ).probe(RuntimeKind.Local)
            assertNotNull(mlxSnapshot)
            assertEquals(EndpointKind.Mlx, mlxSnapshot.endpointKind)
            assertEquals("mlx-community/Qwen3-32B-4bit", mlxSnapshot.resolvedDefaultModelId)
            assertEquals(32_768, mlxSnapshot.models.single().contextWindow)
        }
    }

    @Test
    fun defaultEndpointProbesReuseSingleSharedHttpClient() {
        val first = EndpointProbe()
        val second = EndpointProbe()
        assertTrue(first.httpClient === second.httpClient)
    }

    private fun startServer(
        modelsJson: String,
        tagsJson: String? = null,
        psJson: String? = null,
        propsJson: String? = null,
        serverHeader: String? = null,
    ): Int {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            serverHeader?.let { exchange.responseHeaders.add("Server", it) }
            writeJson(exchange, 200, modelsJson)
        }
        server.createContext("/api/tags") { exchange ->
            if (tagsJson != null) writeJson(exchange, 200, tagsJson) else writeEmpty(exchange, 404)
        }
        server.createContext("/api/ps") { exchange ->
            if (psJson != null) writeJson(exchange, 200, psJson) else writeEmpty(exchange, 404)
        }
        server.createContext("/props") { exchange ->
            if (propsJson != null) writeJson(exchange, 200, propsJson) else writeEmpty(exchange, 404)
        }
        server.start()
        activeServer = server
        return server.address.port
    }

    private fun writeJson(exchange: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun writeEmpty(exchange: com.sun.net.httpserver.HttpExchange, code: Int) {
        exchange.sendResponseHeaders(code, -1)
        exchange.close()
    }
}
