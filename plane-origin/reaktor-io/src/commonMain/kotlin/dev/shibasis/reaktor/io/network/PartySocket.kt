@file:OptIn(ExperimentalUuidApi::class)
package dev.shibasis.reaktor.io.network

import dev.shibasis.reaktor.io.network.websocket.ExponentialBackoffStrategy
import dev.shibasis.reaktor.io.network.websocket.ReconnectionStrategy
import dev.shibasis.reaktor.io.network.websocket.WebSocket
import dev.shibasis.reaktor.io.network.websocket.WebSocketOptions
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val SchemePrefix = Regex("^(http|https|ws|wss)://")

private fun String.isInternalHost(): Boolean =
    startsWith("localhost") ||
        startsWith("127.0.0.1") ||
        startsWith("192.168.") ||
        startsWith("10.") ||
        (startsWith("172.") && split(".").getOrNull(1)?.toIntOrNull()?.let { it in 16..31 } == true) ||
        startsWith("[::ffff:7f00:1]")

typealias QueryProvider = suspend () -> Map<String, String>

typealias HeaderProvider = suspend () -> Map<String, String>

data class PartySocketOptions(
    val host: String,
    val room: String,
    val party: String,
    val prefix: String? = null,
    val path: String? = null,
    val protocol: String? = null,
    val queryProvider: QueryProvider = { emptyMap() },
    val headerProvider: HeaderProvider = { emptyMap() },
    val webSocketOptions: WebSocketOptions = WebSocketOptions(),
    val id: String = Uuid.random().toString(),
    /** Reconnection policy forwarded to [WebSocket] so persistent sockets survive sleep or offline gaps. */
    val reconnectionStrategy: ReconnectionStrategy = ExponentialBackoffStrategy(),
)

open class PartySocket(
    val partyOptions: PartySocketOptions,
    httpClient: HttpClient = http,
) : WebSocket(
    options = partyOptions.webSocketOptions,
    httpClient = httpClient,
    reconnectionStrategy = partyOptions.reconnectionStrategy,
    urlProvider = { buildPartyUrl(partyOptions) },
    headerProvider = partyOptions.headerProvider,
)

suspend fun buildPartyUrl(options: PartySocketOptions): String {
    val host = normalizePartyHost(options.host)
    val path = normalizePartyPath(options.path)
    val protocol = resolvePartyProtocol(options.protocol, host)
    val basePath = options.prefix ?: "parties/${options.party}/${options.room}"
    val queryString = kvToQueryString(mapOf("_pk" to options.id) + options.queryProvider())
    return "$protocol://$host/$basePath$path$queryString"
}

private fun normalizePartyHost(host: String): String =
    host.replace(SchemePrefix, "").trimEnd('/')

private fun normalizePartyPath(path: String?): String {
    require(path?.startsWith("/") != true) { "path must not start with a slash" }
    return path?.let { "/$it" } ?: ""
}

private fun resolvePartyProtocol(explicit: String?, host: String): String =
    explicit ?: if (host.isInternalHost()) "ws" else "wss"

fun kvToQueryString(params: Map<String, String>): String {
    if (params.isEmpty()) return ""
    return params.entries.joinToString("&", prefix = "?") { (key, value) ->
        "${key.encodeURLParameter()}=${value.encodeURLParameter()}"
    }
}
