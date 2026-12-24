package dev.shibasis.reaktor.tooling.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_MAX_REQUEST_BYTES
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_PROTOCOL_VERSION
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_PROTOCOL_VERSIONS
import dev.shibasis.reaktor.mcp.McpMessageHandler
import java.security.MessageDigest
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*

data class LoopbackHttpResponse(
    val body: JsonElement? = null,
    val status: Int = 200,
    val headers: Map<String, String> = emptyMap(),
)

data class BrowserMcpEndpoint(
    val credentials: () -> Pair<String, String>?,
    val handler: McpMessageHandler,
    val discovery: Map<String, String> = emptyMap(),
)

/** Owns a bounded, loopback-only HTTP transport. Tool definitions and authority belong to the host. */
class LoopbackMcpServer private constructor(
    private val server: HttpServer,
    private val executor: java.util.concurrent.ExecutorService,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    fun port(): Int = server.address.port

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    companion object {
        fun start(
            port: Int,
            mcp: () -> McpMessageHandler,
            bearerToken: String? = null,
            read: (path: String, query: Map<String, String>) -> LoopbackHttpResponse? = { _, _ -> null },
        ): LoopbackMcpServer = start(port, mcp, bearerToken, post = { _, _ -> null }, read = read)

        fun start(
            port: Int,
            mcp: () -> McpMessageHandler,
            bearerToken: String? = null,
            post: (path: String, body: String) -> LoopbackHttpResponse?,
            postWithHeaders: ((path: String, body: String, headers: Map<String, List<String>>) -> LoopbackHttpResponse?)? = null,
            read: (path: String, query: Map<String, String>) -> LoopbackHttpResponse? = { _, _ -> null },
            browser: BrowserMcpEndpoint? = null,
            closeConnection: Boolean = false,
        ): LoopbackMcpServer {
            require(port in 0..65535) { "Invalid port" }
            require(bearerToken == null || bearerToken.length >= 32) { "Bearer tokens must contain at least 32 characters" }
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 32)
            val executor = ThreadPoolExecutor(0, 36, 30L, TimeUnit.SECONDS, SynchronousQueue(),
                { runnable -> Thread(runnable, "reaktor-mcp-http").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
            val transport = LoopbackMcpServer(server, executor)
            try {
                server.executor = executor
                server.createContext("/") { exchange ->
                    exchange.use { request ->
                        if (closeConnection) request.responseHeaders.set("Connection", "close")
                        try { request.respond(mcp, read, post, bearerToken, postWithHeaders, browser) }
                        catch (_: Exception) { runCatching { request.send(500, error("Request failed")) } }
                    }
                }
                server.start()
                return transport
            } catch (failure: Throwable) {
                transport.close()
                throw failure
            }
        }

        private fun HttpExchange.respond(
            mcp: () -> McpMessageHandler,
            read: (String, Map<String, String>) -> LoopbackHttpResponse?,
            post: (String, String) -> LoopbackHttpResponse?,
            bearerToken: String?,
            postWithHeaders: ((String, String, Map<String, List<String>>) -> LoopbackHttpResponse?)?,
            browser: BrowserMcpEndpoint?,
        ) {
            responseHeaders.set("Cache-Control", "no-store")
            responseHeaders.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            responseHeaders.set("Access-Control-Allow-Headers", "Content-Type, Mcp-Protocol-Version, Mcp-Session-Id, Authorization, A2A-Version")
            responseHeaders.set("Access-Control-Expose-Headers", "Mcp-Protocol-Version, Mcp-Session-Id")
            val host = requestHeaders["Host"]?.singleOrNull()
            val origin = requestHeaders["Origin"]?.singleOrNull()
            val discoveryPath = requestURI.path == "/reaktor-plus/v1" && browser?.discovery?.isNotEmpty() == true
            val browserPath = requestURI.path == "/browser/mcp" || discoveryPath
            val pairing = if (browserPath) browser?.discovery?.get(origin)?.let { requireNotNull(origin) to it }
                ?: browser?.credentials?.invoke() else null
            if (host == null || !loopbackUri("http://$host", authority = true)) {
                send(403, error("Invalid Host header")); return
            }
            if (if (browserPath) pairing == null || origin != pairing.first
                else requestHeaders.containsKey("Origin") && (origin == null || !loopbackUri(origin))) {
                send(403, error("Origin is not permitted")); return
            }
            if (origin != null) {
                responseHeaders.set("Access-Control-Allow-Origin", origin)
                responseHeaders.set("Vary", "Origin")
            }
            if (browserPath && requestHeaders["Access-Control-Request-Private-Network"]?.singleOrNull() == "true") {
                responseHeaders.set("Access-Control-Allow-Private-Network", "true")
            }
            val requiredToken = if (browserPath) pairing?.second else bearerToken
            if (requiredToken != null && requestMethod != "OPTIONS" && !(discoveryPath && requestMethod == "GET")) {
                val supplied = requestHeaders["Authorization"]?.singleOrNull().orEmpty()
                if (!MessageDigest.isEqual(supplied.toByteArray(), "Bearer $requiredToken".toByteArray())) {
                    send(401, error("Authentication required")); return
                }
            }
            when {
                requestMethod == "OPTIONS" -> send(204, null)
                discoveryPath && requestMethod == "GET" -> send(200, buildJsonObject {
                    put("service", "reaktor-plus"); put("version", 1)
                    put("endpoint", "http://127.0.0.1:${localAddress.port}/browser/mcp")
                    put("token", requireNotNull(pairing).second)
                    putJsonArray("capabilities") { add("inference.ask") }
                    put("maxQuestionChars", 6000)
                })
                requestMethod == "POST" && (requestURI.path == "/mcp" || browserPath && !discoveryPath) -> {
                    val versions = requestHeaders["MCP-Protocol-Version"]
                    if (versions != null && versions.singleOrNull() !in REAKTOR_MCP_PROTOCOL_VERSIONS) {
                        send(400, error("Unsupported MCP protocol version")); return
                    }
                    responseHeaders.set("MCP-Protocol-Version", versions?.singleOrNull() ?: REAKTOR_MCP_PROTOCOL_VERSION)
                    val body = requestBody.readNBytes(REAKTOR_MCP_MAX_REQUEST_BYTES + 1)
                    if (body.size > REAKTOR_MCP_MAX_REQUEST_BYTES) { send(413, error("Request body is too large")); return }
                    val custom = if (browserPath) null else postWithHeaders?.invoke(requestURI.path, body.decodeToString(),
                        requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() })
                    if (custom != null) {
                        custom.headers.forEach { (name, value) -> responseHeaders.set(name, value) }
                        send(custom.status, custom.body)
                        return
                    }
                    val response = (if (browserPath) requireNotNull(browser).handler else mcp()).handle(body.decodeToString())
                    send(if (response == null) 202 else 200, response)
                }
                browserPath -> send(404, error("Not found"))
                requestMethod == "GET" -> {
                    val query = requestURI.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate {
                        decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
                    }
                    val response = read(requestURI.path, query)
                    if (response != null) {
                        response.headers.forEach { (name, value) -> responseHeaders.set(name, value) }
                        send(response.status, response.body)
                    } else {
                        send(404, error("Not found"))
                    }
                }
                requestMethod == "POST" -> {
                    val body = requestBody.readNBytes(REAKTOR_MCP_MAX_REQUEST_BYTES + 1)
                    if (body.size > REAKTOR_MCP_MAX_REQUEST_BYTES) { send(413, error("Request body is too large")); return }
                    val response = postWithHeaders?.invoke(requestURI.path, body.decodeToString(), requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() })
                        ?: post(requestURI.path, body.decodeToString())
                    if (response != null) {
                        response.headers.forEach { (name, value) -> responseHeaders.set(name, value) }
                        send(response.status, response.body)
                    } else {
                        send(404, error("Not found"))
                    }
                }
                else -> send(404, error("Not found"))
            }
        }

        private fun decode(value: String) = URLDecoder.decode(value, Charsets.UTF_8)
        private fun error(message: String) = buildJsonObject { put("error", message) }
        private fun HttpExchange.send(status: Int, response: JsonElement?) {
            if (response == null) { sendResponseHeaders(status, -1); return }
            val bytes = response.toString().toByteArray(Charsets.UTF_8)
            responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            sendResponseHeaders(status, bytes.size.toLong())
            responseBody.write(bytes)
        }

        private fun loopbackUri(value: String, authority: Boolean = false): Boolean = runCatching {
            val uri = URI(value)
            uri.scheme in setOf("http", "https") &&
                uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase() in setOf("127.0.0.1", "localhost", "::1") &&
                uri.userInfo == null && uri.path.isNullOrEmpty() && uri.query == null && uri.fragment == null &&
                uri.port in -1..65535 && (!authority || uri.scheme == "http")
        }.getOrDefault(false)
    }
}
