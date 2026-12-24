package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.local.EndpointConfig
import dev.shibasis.reaktor.conductor.local.stream.awaitCancellable
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Live HTTP discovery probe for OpenAI-compatible local servers (Ollama, llama.cpp, MLX).
 */
class EndpointProbe(
    private val endpointProvider: () -> EndpointConfig = { EndpointConfig.fromEnvironment(System.getenv()) },
    private val http: HttpClient? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val fallbackDelegate: CatalogProbe? = null,
) : CatalogProbe {
    internal val httpClient: HttpClient get() = http ?: SharedProbeHttp
    override suspend fun probe(runtime: RuntimeKind): CatalogSnapshot? {
        if (runtime != RuntimeKind.Local) {
            return fallbackDelegate?.probe(runtime)
        }
        return probeEndpoint(endpointProvider())
    }

    suspend fun probeEndpoint(endpoint: EndpointConfig): CatalogSnapshot {
        val openAiResponse = fetchJson(endpoint, "/v1/models")
        val ollamaTags = fetchJson(endpoint, "/api/tags")
        val ollamaPs = fetchJson(endpoint, "/api/ps")
        val llamaProps = fetchJson(endpoint, "/props")
        if (openAiResponse == null && ollamaTags == null) {
            error(
                "No local model server answered at ${endpoint.baseUrl}. Start Ollama, llama.cpp, or MLX, " +
                    "or set ${EndpointConfig.URL_ENV} to where it listens.",
            )
        }
        val kind = EndpointResponseParser.detectKind(
            kindHint = endpoint.kindHint,
            serverHeader = openAiResponse?.serverHeader,
            openAiBody = openAiResponse?.body,
            hasOllamaTags = ollamaTags != null,
            hasLlamaProps = llamaProps != null,
        )
        val models = EndpointResponseParser.buildModels(
            kind = kind,
            openAiBody = openAiResponse?.body,
            ollamaTagsBody = ollamaTags?.body,
            ollamaPsBody = ollamaPs?.body,
            llamaPropsBody = llamaProps?.body,
        )
        val defaultModel = endpoint.defaultModel?.takeIf { wanted -> models.any { it.id == wanted } }
            ?: models.firstOrNull()?.id
        return CatalogSnapshot(
            runtime = RuntimeKind.Local,
            endpoint = endpoint.baseUrl,
            endpointKind = kind,
            models = models,
            defaultModelId = defaultModel,
            probedAtMillis = clock(),
            origin = ModelOrigin.Probed,
            notes = buildNotes(endpoint, kind, models),
        )
    }

    private data class HttpJsonResponse(
        val body: JsonObject,
        val serverHeader: String?,
    )

    private suspend fun fetchJson(endpoint: EndpointConfig, path: String): HttpJsonResponse? {
        val request = buildGetRequest(endpoint, path)
        val response = runCatchingCancellable {
            httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).awaitCancellable()
        }.getOrNull() ?: return null
        if (response.statusCode() != 200) return null
        val parsed = runCatching { json.parseToJsonElement(response.body()).jsonObject }.getOrNull() ?: return null
        return HttpJsonResponse(parsed, response.headers().firstValue("server").orElse(null))
    }

    private fun buildGetRequest(endpoint: EndpointConfig, path: String): HttpRequest {
        val builder = HttpRequest.newBuilder(URI.create(endpoint.resolvePath(path)))
            .timeout(PROBE_TIMEOUT)
            .GET()
        endpoint.apiKey?.let { builder.header("authorization", "Bearer $it") }
        return builder.build()
    }

    private fun buildNotes(
        endpoint: EndpointConfig,
        kind: EndpointKind,
        models: List<ProbedModel>,
    ): List<String> = buildList {
        if (models.isEmpty()) {
            add("${kind.label} server at ${endpoint.baseUrl} serves no models. Load or pull a model into it.")
        } else {
            add("Probed ${models.size} model(s) from ${kind.label} at ${endpoint.baseUrl}.")
        }
        if (endpoint.isExposedPlaintext) {
            add(
                "Repository text goes to ${endpoint.host} over unencrypted HTTP. " +
                    "Use HTTPS or a loopback server for private code.",
            )
        }
    }

    companion object {
        private val PROBE_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val json = Json { ignoreUnknownKeys = true }
        private val SharedProbeHttp: HttpClient by lazy {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        }
    }
}
