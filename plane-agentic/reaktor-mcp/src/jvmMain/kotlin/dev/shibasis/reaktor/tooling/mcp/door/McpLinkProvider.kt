package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.mcp.MCP_CLIENT_INFO
import dev.shibasis.reaktor.mcp.MCP_REQUEST_CAPABILITIES
import dev.shibasis.reaktor.mcp.MCP_REQUEST_VERSION
import dev.shibasis.reaktor.mcp.MCP_TASKS_VERSION
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.tooling.CallCatalog
import dev.shibasis.reaktor.tooling.CallClaims
import dev.shibasis.reaktor.tooling.CallOutcome
import dev.shibasis.reaktor.tooling.CallProvider
import dev.shibasis.reaktor.tooling.CallRequest
import dev.shibasis.reaktor.tooling.CallResource
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.SafetyPolicy
import dev.shibasis.reaktor.tooling.ToolingCall
import dev.shibasis.reaktor.tooling.ToolingProviderState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.atomic.AtomicLong

/** The handshake era an older server expects. Each provider's era is configured, never probed. */
const val DOOR_LEGACY_PROTOCOL: String = "2025-11-25"

/**
 * Any MCP server, seen as a [CallProvider].
 *
 * It advertises no client capabilities. A provider that wants to ask the user something, sample a
 * model or read roots is told the method does not exist, which is how a server learns to do without.
 */
class McpLinkProvider(
    override val providerId: String,
    private val link: McpLink,
    private val safety: SafetyClass = SafetyClass.UnknownRemoteEffect,
    private val hidden: Set<String> = emptySet(),
    private val protocolVersion: String = DOOR_LEGACY_PROTOCOL,
) : CallProvider {
    private val ids = AtomicLong()
    private val handshake = Mutex()
    @Volatile private var greeted: Long? = null
    @Volatile private var server: JsonObject? = null
    @Volatile private var negotiated: String? = null
    @Volatile private var offersResources = false

    val cheap: Boolean get() = link.cheap
    val safetyClass: SafetyClass get() = safety

    override fun state(): ToolingProviderState = link.state()

    override suspend fun catalog(): CallCatalog {
        greet()
        val tools = pages("tools/list", "tools")
        // Only what the handshake offered. Asking a server for something it never claimed to have is an
        // error on its side and, worse, reads as the provider being down.
        val resources = if (offersResources) {
            runCatchingCancellable { pages("resources/list", "resources") }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val calls = tools.mapNotNull { tool ->
            val name = tool.text("name") ?: return@mapNotNull null
            if (name in hidden) return@mapNotNull null
            val hints = tool["annotations"] as? JsonObject
            ToolingCall(
                provider = providerId,
                name = name,
                description = tool.text("description"),
                inputSchema = tool["inputSchema"] as? JsonObject ?: buildJsonObject { put("type", "object") },
                outputSchema = tool["outputSchema"] as? JsonObject,
                claims = CallClaims(
                    readOnly = hints.flag("readOnlyHint"),
                    destructive = hints.flag("destructiveHint"),
                    idempotent = hints.flag("idempotentHint"),
                    openWorld = hints.flag("openWorldHint"),
                    nativeEffect = ((tool["_meta"] as? JsonObject)?.get("dev.shibasis.reaktor/effect") as? JsonPrimitive)?.contentOrNull
                        ?.let { effect -> SafetyClass.entries.firstOrNull { it.name == effect } },
                ),
                safety = SafetyPolicy(safety),
            )
        }.sortedBy(ToolingCall::name)
        val listed = resources.mapNotNull { resource ->
            CallResource(providerId, resource.text("uri") ?: return@mapNotNull null, resource.text("name") ?: return@mapNotNull null,
                resource.text("description"), resource.text("mimeType"))
        }.sortedBy(CallResource::uri)
        return CallCatalog(
            provider = providerId,
            calls = calls,
            resources = listed,
            digest = digestOf(calls, listed),
            fetchedAtEpochMillis = System.currentTimeMillis(),
            server = server?.text("name"),
            serverVersion = server?.text("version"),
            protocolVersion = negotiated,
        )
    }

    override suspend fun call(request: CallRequest): CallOutcome {
        handshake(request.name)
        val response = ask("tools/call", buildJsonObject { put("name", request.name); put("arguments", request.arguments) })
        (response["error"] as? JsonObject)?.let { failure ->
            return CallOutcome(textResult("${providerId} refused ${request.name}: ${failure.text("message") ?: "unknown error"}", failed = true), failed = true)
        }
        val result = response["result"] as? JsonObject ?: error("$providerId answered ${request.name} without a result")
        return CallOutcome(result, (result["isError"] as? JsonPrimitive)?.booleanOrNull == true)
    }

    override suspend fun read(uri: String): JsonObject {
        greet()
        val seen = mutableSetOf<String>()
        var first: JsonObject? = null
        var header: JsonObject? = null
        val text = StringBuilder()
        var bytes = 0L
        var cursor: String? = null
        repeat(MAX_RESOURCE_PAGES) {
            val response = ask("resources/read", buildJsonObject {
                put("uri", uri)
                cursor?.let { put("cursor", it) }
            })
            (response["error"] as? JsonObject)?.let { error("$providerId could not read $uri: ${it.text("message")}") }
            val page = response["result"] as? JsonObject ?: error("$providerId answered $uri without a result")
            val next = page.text("nextCursor")
            if (cursor == null && next == null) return page
            val content = (page["contents"] as? JsonArray)?.singleOrNull() as? JsonObject
                ?: error("Expected a single text resource per page")
            val metadata = JsonObject(content - "text")
            if (first == null) {
                first = page
                header = metadata
            }
            check(content.text("uri") == uri && metadata == header) { "Resource metadata changed across pages" }
            val part = (content["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: error("Missing resource text")
            bytes += part.encodeToByteArray().size
            check(bytes <= MAX_RESOURCE_BYTES) { "Resource exceeds the read budget" }
            text.append(part)
            if (next == null) {
                val complete = JsonObject(metadata + ("text" to JsonPrimitive(text.toString())))
                val fields = requireNotNull(first) - "nextCursor"
                return JsonObject(fields + ("contents" to JsonArray(listOf(complete))))
            }
            check(seen.add(next)) { "Repeated resource cursor" }
            cursor = next
        }
        error("Too many resource pages")
    }

    override suspend fun close() = link.close()

    /** A failed handshake never sent the call: the only evidence that lets another provider take a mutation. */
    private suspend fun handshake(call: String) {
        val failure = runCatchingCancellable { greet() }.exceptionOrNull() ?: return
        if (failure !is Exception) throw failure
        throw Unavailable("$providerId could not take $call: ${failure.message}", cause = failure, notExecuted = true)
    }

    /** Repeated whenever the link's far end was restarted: a fresh child has never been greeted. */
    private suspend fun greet() {
        if (greeted == link.generation) return
        handshake.withLock {
            if (greeted == link.generation) return
            val modern = protocolVersion == MCP_TASKS_VERSION
            val response = if (modern) ask("server/discover", JsonObject(emptyMap()))
            else ask("initialize", buildJsonObject {
                put("protocolVersion", protocolVersion)
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", "reaktor-door"); put("version", "1") }
            })
            (response["error"] as? JsonObject)?.let { error("$providerId rejected the handshake: ${it.text("message")}") }
            val result = response["result"] as? JsonObject ?: error("$providerId answered the handshake without a result")
            server = result["serverInfo"] as? JsonObject
            negotiated = if (modern) {
                val versions = result["supportedVersions"] as? JsonArray
                check(versions?.contains(JsonPrimitive(protocolVersion)) == true) { "Incompatible MCP version" }
                protocolVersion
            } else result.text("protocolVersion")
            offersResources = (result["capabilities"] as? JsonObject)?.containsKey("resources") == true
            if (!modern) link.exchange(buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            })
            greeted = link.generation
        }
    }

    private suspend fun pages(method: String, field: String): List<JsonObject> {
        val items = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val response = ask(method, buildJsonObject { cursor?.let { put("cursor", it) } })
            (response["error"] as? JsonObject)?.let { error("$providerId: $method failed: ${it.text("message")}") }
            val result = response["result"] as? JsonObject ?: return items
            (result[field] as? JsonArray)?.forEach { (it as? JsonObject)?.let(items::add) }
            check(items.size <= MAX_ITEMS) { "$providerId lists more than $MAX_ITEMS entries" }
            val next = result.text("nextCursor") ?: return items
            check(seen.add(next)) { "$providerId repeated a discovery cursor" }
            cursor = next
        }
        error("$providerId exceeds the discovery page limit")
    }

    private suspend fun ask(method: String, params: JsonObject): JsonObject =
        link.exchange(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "door-${ids.incrementAndGet()}")
            put("method", method)
            if (protocolVersion == MCP_TASKS_VERSION) {
                val metadata = buildJsonObject {
                    put(MCP_REQUEST_VERSION, protocolVersion)
                    putJsonObject(MCP_REQUEST_CAPABILITIES) {}
                    putJsonObject(MCP_CLIENT_INFO) {
                        put("name", "reaktor-door")
                        put("version", "1")
                    }
                }
                put("params", JsonObject(params + ("_meta" to metadata)))
            } else put("params", params)
        }) ?: error("$providerId did not answer $method")

    private fun digestOf(calls: List<ToolingCall>, resources: List<CallResource>): String = sha256Hex(buildString {
        calls.forEach { append(it.name).append('\u0000').append(it.description.orEmpty()).append('\u0000').append(it.inputSchema).append(it.claims).append('\u0001') }
        resources.forEach { append(it.uri).append('\u0000').append(it.name).append('\u0000').append(it.description.orEmpty()).append('\u0001') }
    })

    private companion object {
        const val MAX_RESOURCE_PAGES = 512
        const val MAX_RESOURCE_BYTES = 16 * 1024 * 1024
        const val MAX_PAGES = 50
        const val MAX_ITEMS = 2_000
    }
}

internal fun textResult(text: String, failed: Boolean): JsonObject = buildJsonObject {
    putJsonArray("content") { addJsonObject { put("type", "text"); put("text", text) } }
    put("isError", failed)
}

private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull
private fun JsonObject?.flag(name: String): Boolean? = (this?.get(name) as? JsonPrimitive)?.booleanOrNull
