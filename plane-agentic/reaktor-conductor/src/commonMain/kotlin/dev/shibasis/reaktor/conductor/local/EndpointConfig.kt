package dev.shibasis.reaktor.conductor.local

import dev.shibasis.reaktor.conductor.local.catalog.EndpointKind
import kotlinx.serialization.Serializable

/**
 * Connection configuration for an OpenAI-compatible local model server (Ollama, llama.cpp, MLX,
 * or another local inference runtime).
 */
@Serializable
data class EndpointConfig(
    val baseUrl: String,
    val apiKey: String? = null,
    val kindHint: EndpointKind? = null,
    val defaultModel: String? = null,
) {
    init {
        require(baseUrl.isNotBlank()) { "Local endpoint baseUrl must not be blank" }
        require(baseUrl.startsWith("http://", ignoreCase = true) || baseUrl.startsWith("https://", ignoreCase = true)) {
            "Local endpoint baseUrl must start with http:// or https://"
        }
    }

    val host: String
        get() = extractHost(baseUrl)

    val isLoopback: Boolean
        get() = host.lowercase() in LOOPBACK_HOSTS

    val isExposedPlaintext: Boolean
        get() = baseUrl.startsWith("http://", ignoreCase = true) && !isLoopback

    fun resolvePath(path: String): String {
        val cleanBase = stripApiSuffix(baseUrl)
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return "$cleanBase$cleanPath"
    }

    companion object {
        const val URL_ENV = "REAKTOR_LOCAL_MODEL_URL"
        const val KEY_ENV = "REAKTOR_LOCAL_MODEL_KEY"
        const val MODEL_ENV = "REAKTOR_LOCAL_MODEL"
        const val OLLAMA_HOST_ENV = "OLLAMA_HOST"
        const val LLAMA_URL_ENV = "LLAMA_SERVER_URL"
        const val MLX_URL_ENV = "MLX_SERVER_URL"
        const val DEFAULT_OLLAMA_PORT = 11434
        const val DEFAULT_LLAMA_PORT = 8080
        const val DEFAULT_MLX_PORT = 8000

        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

        fun ollama(
            host: String = "127.0.0.1:$DEFAULT_OLLAMA_PORT",
            apiKey: String? = null,
            defaultModel: String? = null,
        ): EndpointConfig = EndpointConfig(
            baseUrl = normalizeBaseUrl(host, DEFAULT_OLLAMA_PORT),
            apiKey = apiKey?.trim()?.takeIf(String::isNotEmpty),
            kindHint = EndpointKind.Ollama,
            defaultModel = defaultModel?.trim()?.takeIf(String::isNotEmpty),
        )

        fun llamaCpp(
            host: String = "127.0.0.1:$DEFAULT_LLAMA_PORT",
            apiKey: String? = null,
            defaultModel: String? = null,
        ): EndpointConfig = EndpointConfig(
            baseUrl = normalizeBaseUrl(host, DEFAULT_LLAMA_PORT),
            apiKey = apiKey?.trim()?.takeIf(String::isNotEmpty),
            kindHint = EndpointKind.LlamaCpp,
            defaultModel = defaultModel?.trim()?.takeIf(String::isNotEmpty),
        )

        fun mlx(
            host: String = "127.0.0.1:$DEFAULT_MLX_PORT",
            apiKey: String? = null,
            defaultModel: String? = null,
        ): EndpointConfig = EndpointConfig(
            baseUrl = normalizeBaseUrl(host, DEFAULT_MLX_PORT),
            apiKey = apiKey?.trim()?.takeIf(String::isNotEmpty),
            kindHint = EndpointKind.Mlx,
            defaultModel = defaultModel?.trim()?.takeIf(String::isNotEmpty),
        )

        fun fromEnvironment(environment: Map<String, String>): EndpointConfig {
            val apiKey = environment[KEY_ENV]?.trim()?.takeIf(String::isNotEmpty)
            val model = environment[MODEL_ENV]?.trim()?.takeIf(String::isNotEmpty)
            val explicitUrl = environment[URL_ENV]?.trim()?.takeIf(String::isNotEmpty)
            if (explicitUrl != null) {
                return EndpointConfig(
                    baseUrl = normalizeBaseUrl(explicitUrl, defaultPort = null),
                    apiKey = apiKey,
                    kindHint = inferKindFromUrl(explicitUrl),
                    defaultModel = model,
                )
            }
            val llamaUrl = environment[LLAMA_URL_ENV]?.trim()?.takeIf(String::isNotEmpty)
            if (llamaUrl != null) return llamaCpp(llamaUrl, apiKey, model)

            val mlxUrl = environment[MLX_URL_ENV]?.trim()?.takeIf(String::isNotEmpty)
            if (mlxUrl != null) return mlx(mlxUrl, apiKey, model)

            val ollamaHost = environment[OLLAMA_HOST_ENV]?.trim()?.takeIf(String::isNotEmpty)
                ?: "127.0.0.1:$DEFAULT_OLLAMA_PORT"
            return ollama(ollamaHost, apiKey, model)
        }

        fun normalizeBaseUrl(raw: String, defaultPort: Int? = null): String {
            val trimmed = raw.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "Endpoint address must not be blank" }
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val schemeEnd = withScheme.indexOf("://")
            val scheme = withScheme.substring(0, schemeEnd).lowercase()
            require(scheme == "http" || scheme == "https") { "Unsupported endpoint scheme: $scheme" }
            val authorityAndPath = withScheme.substring(schemeEnd + 3)
            val authority = authorityAndPath.substringBefore('/')
            val path = authorityAndPath.substringAfter('/', missingDelimiterValue = "")
            val normalizedAuthority = normalizeAuthority(authority, defaultPort)
            val cleanPath = stripPathSuffix(path)
            return if (cleanPath.isEmpty()) {
                "$scheme://$normalizedAuthority"
            } else {
                "$scheme://$normalizedAuthority/$cleanPath"
            }
        }

        private fun normalizeAuthority(authority: String, defaultPort: Int?): String {
            val clean = authority.trim()
            require(clean.isNotEmpty()) { "Endpoint address needs a host" }
            if (clean.startsWith("[")) {
                val close = clean.indexOf(']')
                require(close > 1) { "Invalid IPv6 host in $clean" }
                val hostPart = clean.substring(0, close + 1)
                val portPart = clean.substring(close + 1)
                return if (portPart.isNotEmpty() || defaultPort == null) {
                    "$hostPart$portPart"
                } else {
                    "$hostPart:$defaultPort"
                }
            }
            val colon = clean.lastIndexOf(':')
            val rawHost = if (colon > 0) clean.substring(0, colon) else clean
            val portPart = if (colon > 0) clean.substring(colon + 1) else null
            val host = if (rawHost == "0.0.0.0") "127.0.0.1" else rawHost
            val port = portPart?.takeIf(String::isNotEmpty) ?: defaultPort?.toString()
            return if (port != null) "$host:$port" else host
        }

        private fun stripApiSuffix(url: String): String {
            val trimmed = url.trimEnd('/')
            return if (trimmed.endsWith("/v1")) trimmed.removeSuffix("/v1") else trimmed
        }

        private fun stripPathSuffix(path: String): String {
            val trimmed = path.trim('/')
            return when {
                trimmed == "v1" -> ""
                trimmed.endsWith("/v1") -> trimmed.removeSuffix("/v1").trim('/')
                else -> trimmed
            }
        }

        private fun extractHost(url: String): String {
            val authority = url.substringAfter("://").substringBefore('/')
            if (authority.startsWith("[")) {
                val end = authority.indexOf(']')
                return if (end > 0) authority.substring(0, end + 1) else authority
            }
            return authority.substringBefore(':')
        }

        private fun inferKindFromUrl(url: String): EndpointKind? {
            val lower = url.lowercase()
            return when {
                ":$DEFAULT_OLLAMA_PORT" in lower || "ollama" in lower -> EndpointKind.Ollama
                "mlx" in lower -> EndpointKind.Mlx
                "llama" in lower -> EndpointKind.LlamaCpp
                else -> null
            }
        }
    }
}
