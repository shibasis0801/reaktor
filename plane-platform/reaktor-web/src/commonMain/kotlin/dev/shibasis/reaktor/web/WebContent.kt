package dev.shibasis.reaktor.web

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

sealed interface WebContent {
    data class Url(val url: String) : WebContent {
        init { require(webOrigin(url) != null && '\u0000' !in url) { "Expected an HTTP or HTTPS URL" } }
    }
    data class Html(val html: String) : WebContent {
        init { require('\u0000' !in html) }
    }
    data class Bundle(val app: WebApp) : WebContent
}

data class WebAsset(val bytes: ByteArray, val mimeType: String) {
    init {
        require(bytes.size <= 8 * 1024 * 1024) { "An asset exceeds 8 MiB" }
        require(mimeType.matches(Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")))
    }
}

interface WebAssetProvider {
    val paths: Set<String>
    fun read(path: String): WebAsset?
}

class WebAssets(assets: Map<String, WebAsset>) : WebAssetProvider {
    private val assets = assets.mapValues { (_, asset) -> asset.copy(bytes = asset.bytes.copyOf()) }
    override val paths = assets.keys.toSet()
    init {
        require(paths.all { webAssetPath(it) == it })
        require(assets.values.sumOf { it.bytes.size.toLong() } <= 64 * 1024 * 1024) { "Bundle exceeds 64 MiB" }
    }
    override fun read(path: String): WebAsset? = assets[webAssetPath(path)]?.let { it.copy(bytes = it.bytes.copyOf()) }
}

operator fun WebAssetProvider.plus(other: WebAssetProvider): WebAssetProvider {
    require(paths.intersect(other.paths).isEmpty()) { "Bundle asset paths collide" }
    val first = this
    return object : WebAssetProvider {
        override val paths = first.paths + other.paths
        override fun read(path: String): WebAsset? = first.read(path) ?: other.read(path)
    }
}

data class WebApp(
    val id: String,
    val revision: String,
    val assets: WebAssetProvider,
    val entrypoint: String = "/index.html",
    val networkOrigins: Set<String> = emptySet(),
    val requiredFeatures: Set<WebFeature> = setOf(WebFeature.Bundles),
    val browserUrl: String? = null,
    val declaredTools: Set<String> = emptySet(),
    val requestedCeiling: CredentialCeiling = CredentialCeiling.None,
    val sandboxed: Boolean = false,
) {
    init {
        require(id.matches(Regex("[a-z][a-z0-9-]{0,47}")))
        require(revision.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        require(webAssetPath(entrypoint) == entrypoint && entrypoint in assets.paths)
        require(assets.paths.all { webAssetPath(it) == it })
        require(networkOrigins.all { webOrigin(it) == it && it.startsWith("https://") })
        require(declaredTools.all { SandboxGuard.TOOL_NAME_REGEX.matches(it) })
        browserUrl?.let { require(webOrigin(it) != null && '#' !in it) }
    }
    val origin: String get() = "https://$id.reaktor.invalid"
    val logicalUrl: String get() = "reaktor://$id/$revision$entrypoint"
    val contentSecurityPolicy: String get() = effectiveContentSecurityPolicy(grant = null)

    fun effectiveContentSecurityPolicy(grant: WebGrant?): String {
        val permittedOrigins = when {
            grant != null && (sandboxed || grant.allowedOrigins.isNotEmpty()) ->
                networkOrigins.intersect(grant.allowedOrigins)

            sandboxed -> emptySet()

            else -> networkOrigins
        }
        val connectSrc = listOf("'self'") + permittedOrigins.sorted()
        val directives = mutableListOf(
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data: blob:",
            "font-src 'self'",
            "worker-src 'self' blob:",
            "connect-src ${connectSrc.joinToString(" ")}",
            "frame-src 'none'",
            "object-src 'none'",
            "base-uri 'none'",
            "form-action 'none'",
        )
        if (sandboxed) {
            directives += "frame-ancestors 'none'"
        }
        return directives.joinToString("; ")
    }
}

@Serializable
enum class WebFeature { Bundles, Bridge, Evaluation, Navigation, History, Zoom, DevTools, EphemeralProfile, PersistentProfile, Downloads, BrowserStorage }

sealed interface WebProfile {
    data object Browser : WebProfile
    data object Ephemeral : WebProfile
    data class Persistent(val id: String) : WebProfile {
        init { require(id == "default" || runCatching { Uuid.parse(id) }.isSuccess) { "Persistent profile IDs are UUIDs or default" } }
    }
}

data class WebViewOptions(
    val profile: WebProfile = WebProfile.Ephemeral,
    val debug: Boolean = false,
    val policy: WebNavigationPolicy = WebNavigationPolicy(),
)

class WebUnavailable(val feature: WebFeature, message: String) : IllegalStateException(message)

data class WebNavigationPolicy(
    val allowedOrigins: Set<String> = emptySet(),
    val loopbackOrigins: Set<String> = emptySet(),
    val privateNetworkOrigins: Set<String> = emptySet(),
    val pinnedTlsOrigins: Map<String, String> = emptyMap(),
) {
    init {
        require(allowedOrigins.all { webOrigin(it) == it && it.startsWith("https://") })
        require(loopbackOrigins.all { webOrigin(it) == it && isLoopbackOrigin(it) })
        require(privateNetworkOrigins.all { webOrigin(it) == it && isPrivateNetworkOrigin(it) })
        require(
            pinnedTlsOrigins.entries.all { (origin, pin) ->
                webOrigin(origin) == origin && isPinnableTlsOrigin(origin) && SPKI_PIN_REGEX.matches(pin)
            },
        )
    }

    fun allows(url: String): Boolean {
        val origin = webOrigin(url) ?: return url == "about:blank"
        if (origin.startsWith("http://")) return origin in loopbackOrigins || origin in privateNetworkOrigins
        return origin in pinnedTlsOrigins ||
            origin in privateNetworkOrigins ||
            allowedOrigins.isEmpty() ||
            origin in allowedOrigins
    }

    fun expectedSpkiPin(url: String): String? = webOrigin(url)?.let(pinnedTlsOrigins::get)
}

fun webOrigin(url: String): String? {
    if (url.any { it <= ' ' || it == '\\' || it == '\u007f' }) return null
    val match = Regex("^(https?)://([^/?#]+)(?:[/?#].*)?$", RegexOption.IGNORE_CASE).matchEntire(url) ?: return null
    val scheme = match.groupValues[1].lowercase()
    val authority = match.groupValues[2].lowercase()
    if ('@' in authority || '%' in authority) return null
    val parts = Regex("^(\\[[0-9a-f:]+\\]|[a-z0-9.-]+)(?::([0-9]{1,5}))?$").matchEntire(authority) ?: return null
    val port = parts.groupValues[2]
    if (port.isNotEmpty() && port.toInt() !in 1..65535) return null
    val suffix = if (port.isEmpty() || (scheme == "https" && port == "443") || (scheme == "http" && port == "80")) "" else ":$port"
    return "$scheme://${parts.groupValues[1]}$suffix"
}

private val SPKI_PIN_REGEX = Regex("^sha256:[0-9a-f]{64}$")
private val IPV4_OCTET_REGEX = Regex("^(?:0|[1-9][0-9]{0,2})$")
private val LOCAL_HOSTNAME_REGEX = Regex("^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+local$")

private fun originHost(origin: String): String? {
    val authority = origin.substringAfter("://", "")
    if (authority.isEmpty()) return null
    return if (authority.startsWith("[")) {
        val end = authority.indexOf(']')
        if (end > 0) authority.substring(0, end + 1) else null
    } else {
        authority.substringBefore(':')
    }
}

private fun isLoopbackHost(host: String): Boolean =
    host == "localhost" || host == "127.0.0.1" || host == "[::1]"

private fun isLoopbackOrigin(origin: String): Boolean =
    origin.startsWith("http://") && originHost(origin)?.let(::isLoopbackHost) == true

private fun isPrivateNetworkHost(host: String): Boolean {
    val octets = parseIpv4Octets(host)
    if (octets != null) {
        val first = octets[0]
        val second = octets[1]
        return first == 10 ||
            (first == 172 && second in 16..31) ||
            (first == 192 && second == 168) ||
            (first == 100 && second in 64..127)
    }
    return LOCAL_HOSTNAME_REGEX.matches(host)
}

private fun parseIpv4Octets(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for (index in parts.indices) {
        val part = parts[index]
        if (!IPV4_OCTET_REGEX.matches(part)) return null
        val value = part.toInt()
        if (value !in 0..255) return null
        octets[index] = value
    }
    return octets
}

private fun isPrivateNetworkOrigin(origin: String): Boolean =
    (origin.startsWith("http://") || origin.startsWith("https://")) &&
        originHost(origin)?.let(::isPrivateNetworkHost) == true

private fun isPinnableTlsOrigin(origin: String): Boolean =
    origin.startsWith("https://") &&
        originHost(origin)?.let { isLoopbackHost(it) || isPrivateNetworkHost(it) } == true

private data class DerElement(val tag: Int, val contents: Int, val end: Int)

private const val DER_SEQUENCE = 0x30
private const val DER_INTEGER = 0x02
private const val DER_EXPLICIT_VERSION = 0xa0
private val tbsFieldsBeforeSpki = intArrayOf(DER_INTEGER, DER_SEQUENCE, DER_SEQUENCE, DER_SEQUENCE, DER_SEQUENCE)

internal fun extractCertificateSpkiDer(certificateDer: ByteArray): ByteArray? {
    val certificate = readDerElement(certificateDer, 0, certificateDer.size)
        ?.takeIf { it.tag == DER_SEQUENCE } ?: return null
    val body = readDerElement(certificateDer, certificate.contents, certificate.end)
        ?.takeIf { it.tag == DER_SEQUENCE } ?: return null
    val first = readDerElement(certificateDer, body.contents, body.end) ?: return null
    var offset = if (first.tag == DER_EXPLICIT_VERSION) first.end else body.contents
    for (tag in tbsFieldsBeforeSpki) {
        val field = readDerElement(certificateDer, offset, body.end)?.takeIf { it.tag == tag } ?: return null
        offset = field.end
    }
    val spki = readDerElement(certificateDer, offset, body.end)?.takeIf { it.tag == DER_SEQUENCE } ?: return null
    return certificateDer.copyOfRange(offset, spki.end)
}

private fun readDerElement(bytes: ByteArray, offset: Int, limit: Int): DerElement? {
    if (offset > limit - 2) return null
    val tag = bytes[offset].toInt() and 0xff
    val initialLength = bytes[offset + 1].toInt() and 0xff
    val lengthBytes = if (initialLength < 0x80) 0 else initialLength and 0x7f
    if (lengthBytes > 4 || initialLength == 0x80) return null
    val contents = offset + 2 + lengthBytes
    if (contents > limit) return null
    var bodyLength = if (lengthBytes == 0) initialLength.toLong() else 0L
    for (index in offset + 2 until contents) {
        bodyLength = (bodyLength shl 8) or (bytes[index].toLong() and 0xff)
    }
    if (bodyLength > limit - contents) return null
    return DerElement(tag, contents, contents + bodyLength.toInt())
}

fun webAssetPath(address: String): String {
    val path = address.substringBefore('?').substringBefore('#')
    require(path.startsWith("/") && '\u0000' !in path && '\\' !in path)
    val decoded = buildString {
        var i = 0
        while (i < path.length) {
            if (path[i] == '%') {
                require(i + 2 < path.length)
                val value = path.substring(i + 1, i + 3).toIntOrNull(16) ?: error("Invalid asset escape")
                require(value in 0x20..0x7e && value != 0x25 && value != 0x5c && value != 0x2f) { "Encoded asset separators are forbidden" }
                append(value.toChar())
                i += 3
            } else append(path[i++])
        }
    }
    require(decoded.split('/').drop(1).all { it.isNotEmpty() && it != "." && it != ".." })
    return decoded
}

internal fun WebContent.documentOrigin(): String? = when (this) {
    is WebContent.Url -> webOrigin(url)
    is WebContent.Html -> null
    is WebContent.Bundle -> app.origin
}
