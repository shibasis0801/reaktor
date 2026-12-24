package dev.shibasis.reaktor.tooling.device.connect

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.DeviceInspection
import dev.shibasis.reaktor.tooling.DeviceViewSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Shared in-process registry of verified physical iPhone WebDriverAgent routes. */
object AppleWdaRegistry {
    private val byCoreId = ConcurrentHashMap<String, AppleWdaRoute>()
    private val byUdid = ConcurrentHashMap<String, AppleWdaRoute>()

    fun register(route: AppleWdaRoute) {
        if (route.coreDeviceId.isNotBlank()) byCoreId[route.coreDeviceId.lowercase()] = route
        if (route.udid.isNotBlank()) byUdid[route.udid.lowercase()] = route
    }

    fun get(coreDeviceId: String?, udid: String? = null): AppleWdaRoute? =
        coreDeviceId?.takeIf(String::isNotBlank)?.let { byCoreId[it.lowercase()] }
            ?: udid?.takeIf(String::isNotBlank)?.let { byUdid[it.lowercase()] }

    fun evict(coreDeviceId: String?, udid: String? = null) {
        coreDeviceId?.takeIf(String::isNotBlank)?.let { byCoreId.remove(it.lowercase()) }
        udid?.takeIf(String::isNotBlank)?.let { byUdid.remove(it.lowercase()) }
    }

    fun clear() {
        byCoreId.clear()
        byUdid.clear()
    }
}

/** Direct JVM HTTP client for WebDriverAgent over the CoreDevice IPv6 tunnel (zero system proxy, zero Python). */
object AppleWdaClient {
    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .proxy(ProxySelector.of(null))
        .connectTimeout(Duration.ofSeconds(3))
        .build()

    private val parser = Json { ignoreUnknownKeys = true }

    fun wdaPortFor(udid: String): Int =
        BASE_WDA_PORT + (udid.substringAfterLast('-').takeLast(12).toLongOrNull(16)?.rem(1000)?.toInt() ?: 0)

    fun mjpegPortFor(wdaPort: Int): Int = wdaPort + MJPEG_PORT_OFFSET

    fun candidateUrls(tunnelAddress: String, udid: String): List<Pair<String, Int>> {
        if (tunnelAddress.isBlank()) return emptyList()
        val host = if (':' in tunnelAddress && !tunnelAddress.startsWith('[')) "[$tunnelAddress]" else tunnelAddress
        val primary = wdaPortFor(udid)
        return listOf(primary, BASE_WDA_PORT).distinct().map { port -> "http://$host:$port" to port }
    }

    /** Loopback USB-forwarded WDA endpoints (e.g. `iproxy` or `idb_companion --forward`). */
    fun loopbackCandidateUrls(udid: String): List<Pair<String, Int>> {
        val primary = wdaPortFor(udid)
        return listOf(primary, BASE_WDA_PORT).distinct().map { port -> "http://127.0.0.1:$port" to port }
    }

    suspend fun probeStatus(baseUrl: String, timeoutMillis: Long = 1_200): JsonObject? =
        requestJson("$baseUrl/status", timeoutMillis = timeoutMillis)
            ?.takeIf { it["value"] is JsonObject }

    suspend fun findLiveRoute(
        coreDeviceId: String,
        udid: String,
        tunnelAddress: String,
        timeoutMillis: Long = 1_000,
        extraCandidates: List<Pair<String, Int>> = emptyList(),
    ): AppleWdaRoute? {
        AppleWdaRegistry.get(coreDeviceId, udid)?.let { cached ->
            if (probeStatus(cached.baseUrl, timeoutMillis) != null) {
                val refreshed = cached.copy(verifiedAtEpochMillis = System.currentTimeMillis())
                AppleWdaRegistry.register(refreshed)
                return refreshed
            }
        }
        val candidates = (
            candidateUrls(tunnelAddress, udid) +
                extraCandidates +
                loopbackCandidateUrls(udid)
            ).distinctBy { it.first }
        for ((url, port) in candidates) {
            if (probeStatus(url, timeoutMillis) != null) {
                val uri = runCatching { URI.create(url) }.getOrNull()
                val rawHost = uri?.host.orEmpty().ifBlank { tunnelAddress.ifBlank { "127.0.0.1" } }
                val host = if (':' in rawHost && !rawHost.startsWith('[')) "[$rawHost]" else rawHost
                val route = AppleWdaRoute(
                    coreDeviceId = coreDeviceId,
                    udid = udid,
                    baseUrl = url,
                    mjpegUrl = "http://$host:${mjpegPortFor(port)}",
                    tunnelAddress = tunnelAddress,
                    port = port,
                    verifiedAtEpochMillis = System.currentTimeMillis(),
                )
                AppleWdaRegistry.register(route)
                return route
            }
        }
        return null
    }

    suspend fun isLocked(baseUrl: String): Boolean? =
        requestJson("$baseUrl/wda/locked", timeoutMillis = 2_000)
            ?.get("value")?.jsonPrimitive?.booleanOrNull

    suspend fun sourceXml(baseUrl: String, timeoutSeconds: Long = 60): String? =
        requestJson(
            "$baseUrl/source?format=xml&excluded_attributes=visible,accessible",
            timeoutMillis = timeoutSeconds * 1_000,
        )?.get("value")?.jsonPrimitive?.contentOrNull

    suspend fun verifiedHierarchy(baseUrl: String, timeoutSeconds: Long = 60): DeviceViewSnapshot? {
        val xml = sourceXml(baseUrl, timeoutSeconds) ?: return null
        return runCatching { DeviceInspection.webDriverSource(xml) }.getOrNull()
    }

    suspend fun screenshotPng(baseUrl: String, timeoutMillis: Long = 5_000): ByteArray? {
        val base64 = requestJson("$baseUrl/screenshot", timeoutMillis = timeoutMillis)
            ?.get("value")?.jsonPrimitive?.contentOrNull
            ?.takeIf(String::isNotBlank)
            ?: return null
        return runCatching { Base64.getMimeDecoder().decode(base64) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    suspend fun windowSize(baseUrl: String): Pair<Float, Float>? {
        val sessionId = activeSessionId(baseUrl)
        val path = if (sessionId != null) "$baseUrl/session/$sessionId/window/size" else "$baseUrl/window/size"
        val value = requestJson(path, timeoutMillis = 2_000)?.get("value") as? JsonObject ?: return null
        val width = value["width"]?.jsonPrimitive?.floatOrNull ?: return null
        val height = value["height"]?.jsonPrimitive?.floatOrNull ?: return null
        return if (width > 0f && height > 0f) width to height else null
    }

    suspend fun tap(baseUrl: String, xPoints: Int, yPoints: Int): Boolean {
        val sessionId = activeSessionId(baseUrl) ?: return false
        val body = buildJsonObject {
            put("actions", buildJsonArray {
                add(pointerAction(listOf(
                    moveAction(xPoints, yPoints, 0),
                    buildJsonObject { put("type", "pointerDown"); put("button", 0) },
                    buildJsonObject { put("type", "pause"); put("duration", 40) },
                    buildJsonObject { put("type", "pointerUp"); put("button", 0) },
                )))
            })
        }.toString()
        return requestJson("$baseUrl/session/$sessionId/actions", method = "POST", body = body, timeoutMillis = 5_000) != null
    }

    suspend fun swipe(baseUrl: String, fromX: Int, fromY: Int, toX: Int, toY: Int, durationMillis: Int): Boolean {
        val sessionId = activeSessionId(baseUrl) ?: return false
        val moveMs = durationMillis.coerceIn(80, 2_000)
        val body = buildJsonObject {
            put("actions", buildJsonArray {
                add(pointerAction(listOf(
                    moveAction(fromX, fromY, 0),
                    buildJsonObject { put("type", "pointerDown"); put("button", 0) },
                    moveAction(toX, toY, moveMs),
                    buildJsonObject { put("type", "pointerUp"); put("button", 0) },
                )))
            })
        }.toString()
        return requestJson("$baseUrl/session/$sessionId/actions", method = "POST", body = body, timeoutMillis = 5_000) != null
    }

    suspend fun pressHome(baseUrl: String): Boolean =
        requestJson("$baseUrl/wda/homescreen", method = "POST", body = "{}", timeoutMillis = 3_000) != null

    suspend fun sendKeys(baseUrl: String, text: String): Boolean {
        val sessionId = activeSessionId(baseUrl) ?: return false
        val body = buildJsonObject {
            put("value", buildJsonArray { text.forEach { ch -> add(JsonPrimitive(ch.toString())) } })
        }.toString()
        return requestJson("$baseUrl/session/$sessionId/wda/keys", method = "POST", body = body, timeoutMillis = 5_000) != null
    }

    suspend fun openUrl(baseUrl: String, url: String): Boolean {
        val sessionId = activeSessionId(baseUrl) ?: return false
        val body = buildJsonObject { put("url", url) }.toString()
        return requestJson("$baseUrl/session/$sessionId/url", method = "POST", body = body, timeoutMillis = 5_000) != null
    }

    suspend fun activeSessionId(baseUrl: String): String? {
        val status = probeStatus(baseUrl, timeoutMillis = 1_500)
        val existing = status?.get("sessionId")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        if (existing != null) return existing
        val created = requestJson(
            "$baseUrl/session",
            method = "POST",
            body = """{"capabilities":{"alwaysMatch":{},"firstMatch":[{}]}}""",
            timeoutMillis = 5_000,
        ) ?: return null
        return created["sessionId"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: (created["value"] as? JsonObject)?.get("sessionId")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
    }

    suspend fun requestJson(
        url: String,
        method: String = "GET",
        body: String = "",
        timeoutMillis: Long = 2_000,
    ): JsonObject? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMillis.coerceAtLeast(200)))
                .header("Content-Type", "application/json")
            val publisher = if (body.isNotEmpty()) HttpRequest.BodyPublishers.ofString(body) else HttpRequest.BodyPublishers.noBody()
            val request = when (method.uppercase()) {
                "POST" -> builder.POST(publisher).build()
                "DELETE" -> builder.DELETE().build()
                else -> builder.GET().build()
            }
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) return@runCatchingCancellable null
            val text = response.body().take(MAX_BODY_CHARS)
            val parsed = parser.parseToJsonElement(text) as? JsonObject ?: return@runCatchingCancellable null
            val hasDriverError = (parsed["value"] as? JsonObject)?.get("error") != null
            if (hasDriverError) null else parsed
        }.getOrNull()
    }

    private fun pointerAction(steps: List<JsonObject>): JsonObject = buildJsonObject {
        put("type", "pointer")
        put("id", "finger1")
        put("parameters", buildJsonObject { put("pointerType", "touch") })
        put("actions", buildJsonArray { steps.forEach(::add) })
    }

    private fun moveAction(x: Int, y: Int, duration: Int): JsonObject = buildJsonObject {
        put("type", "pointerMove")
        put("duration", duration)
        put("x", x)
        put("y", y)
    }

    private const val BASE_WDA_PORT = 8100
    private const val MJPEG_PORT_OFFSET = 1000
    private const val MAX_BODY_CHARS = 4 * 1024 * 1024
}
