package dev.shibasis.reaktor.cloud.http

import dev.shibasis.reaktor.cloud.api.CloudDeclarations
import dev.shibasis.reaktor.core.framework.lenientJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.net.URI
import java.net.http.HttpRequest

@Serializable
data class CredentialName(
    val file: String,
    val key: String,
    @Transient internal val origin: File? = null,
    @Transient internal val declaration: File? = null,
    @Transient internal val field: String = "credential.file",
)

class ResolvedCredential(val value: String, val source: String) {
    internal fun header(key: String): String = headerValue(value, source, key)
}

internal class InvalidHeaderValue(source: String, key: String) :
    IllegalStateException("Invalid HTTP header value at $source ($key)")

internal fun headerValue(value: String, source: String, key: String): String {
    if (value.any { it !in ' '..'~' && it !in '\u00A0'..'\u00FF' }) throw InvalidHeaderValue(source, key)
    return value
}

internal fun HttpRequest.Builder.safeHeader(name: String, value: String): HttpRequest.Builder {
    val key = name.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,128}")) } ?: "header"
    return try {
        header(name, headerValue(value, "request headers", key))
    } catch (_: IllegalArgumentException) {
        throw InvalidHeaderValue("request headers", key)
    }
}

internal fun sameHttpOrigin(first: String, second: String, httpsOnly: Boolean = false): Boolean {
    fun origin(url: String): Triple<String, String, Int>? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (uri.rawUserInfo != null || (uri.port != -1 && uri.port !in 1..65535)) return null
        val defaultPort = when (scheme) {
            "https" -> 443
            "http" -> if (httpsOnly) return null else 80
            else -> return null
        }
        return Triple(scheme, host, uri.port.takeUnless { it == -1 } ?: defaultPort)
    }
    return origin(first)?.let { it == origin(second) } == true
}

class Credentials(workspace: File, private val environment: (String) -> String? = System::getenv) {
    private val paths by lazy { CheckoutConfig(workspace) }

    fun resolve(name: CredentialName): String = resolveWithSource(name).value

    fun resolveWithSource(name: CredentialName): ResolvedCredential = resolveWithSource(name, ambient = true, shared = true)

    internal fun resolveGrafana(name: CredentialName, destination: String): ResolvedCredential {
        val declaration = CloudDeclarations.shared(paths)
        val approved = declaration?.grafana?.url?.let { sameHttpOrigin(it, destination, httpsOnly = true) } == true
        val standalone = declaration == null && CloudDeclarations.standalone(paths)?.grafana?.url?.let {
            sameHttpOrigin(it, destination, httpsOnly = true)
        } == true
        return resolveWithSource(name, ambient = approved || standalone, shared = approved)
    }

    private fun resolveWithSource(name: CredentialName, ambient: Boolean, shared: Boolean): ResolvedCredential {
        if (ambient) environment(name.key)?.takeIf { it.isNotBlank() }?.let {
            return ResolvedCredential(it, name.key)
        }
        val origin = name.origin?.toPath() ?: paths.workspace
        if (!shared && origin != paths.workspace) throw MissingCredential(name.file, setOf(name.key))
        val telemetry = name.file == SharedTelemetry
        val file = if (telemetry) {
            if (shared) paths.shared(SharedTelemetry) else null
        } else {
            val location = CheckoutConfig.locator(origin, name.file, name.declaration?.toPath(), name.field)
            if (!shared && location.path == paths.workspace.resolve(SharedTelemetry)) null else location.snapshot()
        } ?: throw MissingCredential(name.file, setOf(name.key))
        val value = readConfig(file) { text ->
            val found = if (telemetry) {
                val entry = (Json.parseToJsonElement(text) as? JsonObject)?.get(name.key) as? JsonPrimitive
                entry?.takeIf { it.isString }?.content
            } else values(text)[name.key]
            found?.takeIf(String::isNotBlank) ?: if (telemetry) throw ConfigInputException(file.path)
                else throw MissingCredential(file.toString(), setOf(name.key))
        }
        CheckoutConfig.selected(file.toString())
        return ResolvedCredential(value, file.toString())
    }

    fun telemetry(key: String): ResolvedCredential = resolveWithSource(CredentialName(SharedTelemetry, key))

    fun telemetry(key: String, destination: String): ResolvedCredential {
        val declaration = CloudDeclarations.shared(paths)
        check(declaration == null || declaration.grafana?.url?.let { sameHttpOrigin(it, destination, httpsOnly = true) } == true) {
            "Telemetry origin mismatch"
        }
        return telemetry(key)
    }

    private fun values(text: String): Map<String, String> {
        if (text.trimStart().startsWith("{")) return (lenientJson.parseToJsonElement(text) as? JsonObject).orEmpty()
            .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.let { key to it.content } }.toMap()
        return text.lineSequence().mapNotNull { line -> Assignment.matchEntire(line.trim())?.destructured?.let { (key, raw) -> key to raw.unquoted() } }.toMap()
    }

    private fun String.unquoted(): String = trim().let { value ->
        if (value.length >= 2 && value.first() == value.last() && value.first() in "'\"") value.substring(1, value.lastIndex) else value
    }

    companion object {
        const val SharedTelemetry = "config/telemetry/telemetry.prod.json"
        private val Assignment = Regex("(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)")
    }
}
