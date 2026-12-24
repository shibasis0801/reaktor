package dev.shibasis.reaktor.conductor.gateway

import dev.shibasis.reaktor.cloud.cloudflare.AiCompletion
import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.EffortSupport
import dev.shibasis.reaktor.conductor.ModelChoice
import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LocalLoraAdapter(val id: Int, val path: String, val scale: Float)

class LocalModelServer(
    val base: URI,
    private val key: String? = null,
    private val http: HttpClient = SharedHttp,
) {
    val exposed: Boolean get() = base.scheme == "http" && base.host !in Loopback

    private fun request(path: String, timeout: Duration): HttpRequest.Builder = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
        .apply { key?.let { header("authorization", "Bearer $it") } }

    fun models(): List<String> = modelEntries().map { it.first }

    private fun modelEntries(): List<Pair<String, Int?>> {
        val response = http.send(request("/v1/models", Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "$base answered ${response.statusCode()} for its model list" }
        return (Json.parseToJsonElement(response.body()).jsonObject["data"] as? JsonArray).orEmpty()
            .mapNotNull { entry ->
                val obj = entry as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val meta = obj["meta"] as? JsonObject
                val ctx = (meta?.get("n_ctx") as? JsonPrimitive)?.intOrNull
                    ?: (obj["context_length"] as? JsonPrimitive)?.intOrNull
                    ?: (obj["max_model_len"] as? JsonPrimitive)?.intOrNull
                id to ctx
            }
    }

    fun window(model: String): Int? =
        runCatching { modelEntries().firstOrNull { it.first == model }?.second }.getOrNull()
            ?: contextFromProps()
            ?: contextFromOllama(model)

    fun loraAdapters(): List<LocalLoraAdapter> {
        val response = runCatching {
            http.send(request("/lora-adapters", Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString())
        }.getOrNull() ?: return emptyList()
        if (response.statusCode() != 200) return emptyList()
        val array = runCatching { Json.parseToJsonElement(response.body()) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val path = (obj["path"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val scale = (obj["scale"] as? JsonPrimitive)?.floatOrNull ?: 0f
            LocalLoraAdapter(id, path, scale)
        }
    }

    fun setLoraAdapters(scales: Map<Int, Float>) {
        val payload = buildJsonArray {
            scales.forEach { (id, scale) ->
                addJsonObject {
                    put("id", id)
                    put("scale", scale)
                }
            }
        }
        val req = request("/lora-adapters", Duration.ofSeconds(5))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()
        val response = http.send(req, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "HTTP ${response.statusCode()} setting LoRA adapters: ${response.body().take(300)}" }
    }

    private fun contextFromProps(): Int? {
        val body = getJson("/props") ?: return null
        val defaults = body["default_generation_settings"] as? JsonObject
        return (defaults?.get("n_ctx") as? JsonPrimitive)?.intOrNull
            ?: (body["n_ctx"] as? JsonPrimitive)?.intOrNull
    }

    private fun contextFromOllama(model: String): Int? {
        val body = getJson("/api/ps") ?: return null
        return (body["models"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { (it["name"] as? JsonPrimitive)?.contentOrNull == model || (it["model"] as? JsonPrimitive)?.contentOrNull == model }
            ?.let { (it["context_length"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }
    }

    private fun getJson(path: String): JsonObject? {
        val response = runCatching {
            http.send(request(path, Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString())
        }.getOrNull() ?: return null
        if (response.statusCode() != 200) return null
        return runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
    }

    suspend fun complete(body: JsonObject, timeout: Duration = DefaultTimeout): AiCompletion =
        Gates.computeIfAbsent(base) { Mutex() }.withLock {
            val started = System.currentTimeMillis()
            val request = request("/v1/chat/completions", timeout)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build()
            val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).awaitCancellable()
            check(response.statusCode() == 200) { "HTTP ${response.statusCode()}: ${response.body().take(500)}" }
            AiCompletion(Json.parseToJsonElement(response.body()).jsonObject, logId = null, millis = System.currentTimeMillis() - started)
        }

    suspend fun route(): ChatRoute {
        val served = try {
            withContext(Dispatchers.IO) { modelEntries() }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            error(absent())
        }
        val model = served.firstOrNull()?.first ?: error("The local model server at $base serves no models. Load or pull a model into it.")
        val advertised = served.toMap()
        return ChatRoute(
            label = "Local server $base",
            defaultModel = model,
            window = { name -> advertised[name] ?: withContext(Dispatchers.IO) { contextFromProps() ?: contextFromOllama(name) } },
        ) { body, metadata ->
            val budgetTimeout = metadata["timeoutMillis"]?.toLongOrNull()?.coerceAtLeast(10_000L)?.let(Duration::ofMillis) ?: DefaultTimeout
            complete(body, budgetTimeout)
        }
    }

    fun capability(): ProviderCapability {
        val served = runCatching { models() }
        return ProviderCapability(
            runtime = RuntimeKind.Local,
            executable = null,
            version = served.fold({ "OpenAI-compatible server at $base" }, { null }),
            effort = LocalEfforts.takeIf { served.isSuccess },
            models = served.getOrDefault(emptyList()).map { ModelChoice(it, it) },
            defaultModel = served.getOrNull()?.firstOrNull(),
            notes = listOf(served.fold(
                { "An open model served through the OpenAI-compatible chat API. It reads the workspace through confined read, search and list tools and never edits files." },
                { absent() })) + listOfNotNull(
                "Repository text goes to ${base.host} over unencrypted HTTP. Use HTTPS, or a server on this machine, for code that must not cross the network in the clear.".takeIf { exposed }))
    }

    private fun absent() = "No local model server answered at $base. Start an OpenAI-compatible model server such as Ollama, " +
        "LM Studio or llama.cpp, or set $UrlVariable to where it listens."

    companion object {
        const val UrlVariable = "REAKTOR_LOCAL_MODEL_URL"
        const val KeyVariable = "REAKTOR_LOCAL_MODEL_KEY"
        private val DefaultTimeout = Duration.ofMinutes(10)
        private val LocalEfforts = EffortSupport(
            supported = listOf("low", "medium", "high").map(::NativeEffort),
            default = NativeEffort("high"),
            source = "local OpenAI-compatible server",
        )
        private val Loopback = setOf("127.0.0.1", "localhost", "::1", "[::1]")
        private val Gates = ConcurrentHashMap<URI, Mutex>()
        private val SharedHttp: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build() }

        private suspend fun <T> CompletableFuture<T>.awaitCancellable(): T = suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel(true) }
            whenComplete { value, error ->
                if (error == null) continuation.resume(value)
                else continuation.resumeWithException(error.cause ?: error)
            }
        }

        fun fromEnvironment(environment: Map<String, String> = System.getenv()): LocalModelServer =
            LocalModelServer(address(environment[UrlVariable], environment["OLLAMA_HOST"]), environment[KeyVariable]?.trim()?.takeIf(String::isNotEmpty))

        fun address(url: String?, ollamaHost: String? = null): URI {
            url?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
                val parsed = URI(if ("://" in value) value else "http://$value")
                return URI(parsed.scheme, null, requireNotNull(parsed.host) { "$UrlVariable needs a host" }, parsed.port, null, null, null)
            }
            val value = ollamaHost?.trim()?.takeIf { it.isNotEmpty() } ?: "127.0.0.1:11434"
            val parsed = URI(if ("://" in value) value else "http://$value")
            val name = parsed.host?.takeUnless { it == "0.0.0.0" } ?: "127.0.0.1"
            val port = parsed.port.takeIf { it > 0 } ?: 11434
            return URI(parsed.scheme ?: "http", null, name, port, null, null, null)
        }
    }
}

class LocalModelRuntime(
    server: () -> LocalModelServer = { LocalModelServer.fromEnvironment() },
    clock: () -> Long = System::currentTimeMillis,
) : AgentRuntime by ChatToolRuntime(RuntimeKind.Local, clock, { server().route() })
