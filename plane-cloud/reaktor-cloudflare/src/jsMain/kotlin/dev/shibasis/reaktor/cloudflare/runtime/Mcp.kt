package dev.shibasis.reaktor.cloudflare.runtime

import dev.shibasis.reaktor.auth.graph.RouteKind
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.cloudflare.CloudflareContext
import dev.shibasis.reaktor.cloudflare.Hono
import dev.shibasis.reaktor.cloudflare.cloudflare
import dev.shibasis.reaktor.cloudflare.cloudflareContext
import dev.shibasis.reaktor.cloudflare.context
import dev.shibasis.reaktor.cloudflare.find
import dev.shibasis.reaktor.cloudflare.mcp.MCP_PROTOCOL_HEADER
import dev.shibasis.reaktor.cloudflare.mcp.McpAccessResult
import dev.shibasis.reaktor.cloudflare.mcp.McpExposure
import dev.shibasis.reaktor.cloudflare.mcp.McpExposureGuard
import dev.shibasis.reaktor.cloudflare.mcp.McpProtocolNegotiator
import dev.shibasis.reaktor.cloudflare.mcp.McpToolPolicy
import dev.shibasis.reaktor.cloudflare.mcp.SUPPORTED_MCP_PROTOCOL_VERSIONS
import dev.shibasis.reaktor.cloudflare.on
import dev.shibasis.reaktor.cloudflare.put
import dev.shibasis.reaktor.cloudflare.security.RouteGate
import dev.shibasis.reaktor.cloudflare.security.admit
import dev.shibasis.reaktor.cloudflare.security.marked
import dev.shibasis.reaktor.cloudflare.security.refusedResponse
import dev.shibasis.reaktor.cloudflare.workerResponse
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlinx.serialization.json.*

/**
 * MCP (Model Context Protocol) server framework for Cloudflare Workers.
 *
 * Implements the Streamable HTTP transport (POST-based JSON-RPC).
 * Compatible with Claude Desktop, Cursor, and any MCP-compliant client.
 */

// ── Tool Schema Builder ─────────────────────────────────────────────

class McpToolSchema(val name: String, val description: String) {
    private val properties = mutableMapOf<String, JsonObject>()
    private val required = mutableListOf<String>()

    fun string(name: String, description: String, required: Boolean = false) {
        properties[name] = buildJsonObject {
            put("type", "string")
            put("description", description)
        }
        if (required) this.required.add(name)
    }

    fun enum(name: String, description: String, values: List<String>, required: Boolean = false) {
        properties[name] = buildJsonObject {
            put("type", "string")
            put("description", description)
            putJsonArray("enum") { values.forEach(::add) }
        }
        if (required) this.required.add(name)
    }

    fun integer(name: String, description: String, required: Boolean = false) {
        properties[name] = buildJsonObject {
            put("type", "integer")
            put("description", description)
        }
        if (required) this.required.add(name)
    }

    fun boolean(name: String, description: String, required: Boolean = false) {
        properties[name] = buildJsonObject {
            put("type", "boolean")
            put("description", description)
        }
        if (required) this.required.add(name)
    }

    fun array(name: String, description: String, itemType: String = "string", required: Boolean = false) {
        properties[name] = buildJsonObject {
            put("type", "array")
            put("description", description)
            putJsonObject("items") { put("type", itemType) }
        }
        if (required) this.required.add(name)
    }

    fun property(name: String, schema: JsonObject, required: Boolean = false) {
        properties[name] = schema
        if (required) this.required.add(name)
    }

    internal fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            properties.forEach { (key, value) -> put(key, value) }
        }
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach(::add) }
        }
    }
}

// ── Tool Result ─────────────────────────────────────────────────────

sealed class McpToolResult {
    class Text(val text: String) : McpToolResult()
    class Error(val message: String, val text: String? = null) : McpToolResult()

    internal fun toJson(): JsonObject = when (this) {
        is Text -> buildJsonObject {
            putJsonArray("content") {
                addJsonObject {
                    put("type", "text")
                    put("text", text)
                }
            }
        }
        is Error -> buildJsonObject {
            putJsonArray("content") {
                addJsonObject {
                    put("type", "text")
                    put("text", text ?: message)
                }
            }
            put("isError", true)
        }
    }
}

fun mcpText(text: String) = McpToolResult.Text(text)

fun mcpJson(value: JsonElement) = McpToolResult.Text(json.encodeToString(value))

fun mcpError(message: String) = McpToolResult.Error(message)

// ── Tool Context (available to handlers) ────────────────────────────

class McpToolContext(
    val arguments: JsonObject,
    val cloudflare: CloudflareContext?,
    val auth: AuthContext? = null,
    val protocolVersion: String = McpProtocolNegotiator.negotiate(null),
) {
    fun string(name: String): String? =
        arguments[name]?.jsonPrimitive?.contentOrNull

    fun stringRequired(name: String): String =
        string(name) ?: error("Missing required argument: $name")

    fun int(name: String): Int? =
        arguments[name]?.jsonPrimitive?.intOrNull

    fun boolean(name: String): Boolean? =
        arguments[name]?.jsonPrimitive?.booleanOrNull

    fun stringList(name: String): List<String>? =
        arguments[name]?.jsonArray?.map { it.jsonPrimitive.content }
}

typealias McpToolHandler = suspend McpToolContext.() -> McpToolResult

const val MCP_APP_MIME_TYPE: String = "text/html;profile=mcp-app"

data class McpToolUi(
    val resourceUri: String,
    val visibility: Set<String> = setOf("model", "app"),
) {
    init {
        require(resourceUri.isNotBlank()) { "McpToolUi resourceUri must not be blank" }
        require(visibility.isNotEmpty() && visibility.all { it.isNotBlank() }) {
            "McpToolUi visibility must contain non-blank entries"
        }
    }
}

class McpResourceContext(
    val uri: String,
    val cloudflare: CloudflareContext?,
    val auth: AuthContext? = null,
)

typealias McpResourceReader = suspend McpResourceContext.() -> String

// ── Server ──────────────────────────────────────────────────────────

private data class RegisteredTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val policy: McpToolPolicy,
    val ui: McpToolUi?,
    val handler: McpToolHandler,
)

private data class RegisteredResource(
    val uri: String,
    val name: String,
    val description: String,
    val mimeType: String,
    val policy: McpToolPolicy,
    val read: McpResourceReader,
)

class McpServer(
    private val name: String,
    private val version: String,
    private val instructions: String? = null,
) {
    private val tools = mutableListOf<RegisteredTool>()
    private val resources = mutableListOf<RegisteredResource>()

    fun tool(
        name: String,
        description: String,
        exposure: McpExposure = McpExposure.AUTHENTICATED,
        requiredCapability: String? = null,
        allowDelegation: Boolean = false,
        schema: McpToolSchema.() -> Unit = {},
        handler: McpToolHandler,
    ) {
        registerTool(name, description, McpToolPolicy(exposure, requiredCapability, allowDelegation), null, schema, handler)
    }

    fun tool(
        name: String,
        description: String,
        schema: McpToolSchema.() -> Unit,
        handler: McpToolHandler,
    ) = registerTool(name, description, McpToolPolicy(McpExposure.AUTHENTICATED), null, schema, handler)

    fun tool(
        name: String,
        description: String,
        schema: McpToolSchema.() -> Unit,
        ui: McpToolUi,
        handler: McpToolHandler,
    ) = registerTool(name, description, McpToolPolicy(McpExposure.AUTHENTICATED), ui, schema, handler)

    private fun registerTool(
        name: String,
        description: String,
        policy: McpToolPolicy,
        ui: McpToolUi?,
        schema: McpToolSchema.() -> Unit,
        handler: McpToolHandler,
    ) {
        val builder = McpToolSchema(name, description)
        builder.schema()
        tools.add(RegisteredTool(name, description, builder.build(), policy, ui, handler))
    }

    fun resource(
        uri: String,
        name: String,
        description: String,
        mimeType: String = "application/json",
        exposure: McpExposure = McpExposure.AUTHENTICATED,
        read: McpResourceReader,
    ) {
        require(uri.isNotBlank()) { "Resource URI must not be blank" }
        val policy = McpToolPolicy(exposure, requiredCapability = null, allowDelegation = false)
        resources.add(RegisteredResource(uri, name, description, mimeType, policy, read))
    }

    /**
     * Handle a single JSON-RPC request body and return the response body.
     * Returns empty string for notifications (no id).
     */
    suspend fun handleRequest(
        body: String,
        context: CloudflareContext? = null,
        auth: AuthContext? = null,
        headerProtocolVersion: String? = null,
    ): String {
        val element = runCatching { json.parseToJsonElement(body) }.getOrElse {
            return jsonRpcError(null, -32700, "Parse error: ${it.message}")
        }

        if (element is JsonArray) {
            if (element.isEmpty()) {
                return jsonRpcError(null, -32600, "Invalid request: empty batch")
            }
            val responses = element.mapNotNull { item ->
                val obj = item as? JsonObject
                    ?: return@mapNotNull jsonRpcErrorObject(null, -32600, "Invalid request: expected JSON object")
                handleSingle(obj, context, auth, headerProtocolVersion)
            }
            return if (responses.isEmpty()) "" else JsonArray(responses).toString()
        }

        val requestObject = element as? JsonObject
            ?: return jsonRpcError(null, -32600, "Invalid request: expected JSON object")
        val response = handleSingle(requestObject, context, auth, headerProtocolVersion) ?: return ""
        return response.toString()
    }

    private suspend fun handleSingle(
        request: JsonObject,
        context: CloudflareContext?,
        auth: AuthContext?,
        headerProtocolVersion: String?,
    ): JsonObject? {
        val id = request["id"]
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: return jsonRpcErrorObject(id, -32600, "Invalid request: missing method")
        val params = parseJsonParams(request["params"])
            ?: return jsonRpcErrorObject(id, -32600, "Invalid request: params must be a JSON object")
        if (id == null || id is JsonNull) return null
        val protocolVersion = McpProtocolNegotiator.negotiate(
            params["protocolVersion"]?.jsonPrimitive?.contentOrNull ?: headerProtocolVersion,
        )
        val result = dispatchRpcMethod(method, params, context, auth, protocolVersion)
            ?: return jsonRpcErrorObject(id, -32601, "Method not found: $method")
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
    }

    private fun parseJsonParams(rawParams: JsonElement?): JsonObject? = when (rawParams) {
        null, is JsonNull -> JsonObject(emptyMap())
        is JsonObject -> rawParams
        else -> null
    }

    private suspend fun dispatchRpcMethod(
        method: String,
        params: JsonObject,
        context: CloudflareContext?,
        auth: AuthContext?,
        protocolVersion: String,
    ): JsonObject? = when (method) {
        "initialize" -> handleInitialize(protocolVersion)
        "tools/list" -> handleToolsList(auth)
        "tools/call" -> handleToolsCall(params, context, auth, protocolVersion)
        "resources/list" -> handleResourcesList(auth)
        "resources/read" -> handleResourcesRead(params, context, auth)
        "ping" -> buildJsonObject {}
        else -> null
    }

    private fun handleInitialize(negotiatedVersion: String): JsonObject = buildJsonObject {
        put("protocolVersion", negotiatedVersion)
        putJsonArray("supportedVersions") { SUPPORTED_MCP_PROTOCOL_VERSIONS.forEach(::add) }
        putJsonObject("capabilities") {
            putJsonObject("tools") {
                put("listChanged", false)
            }
            if (resources.isNotEmpty()) {
                putJsonObject("resources") {
                    put("listChanged", false)
                    put("subscribe", false)
                }
            }
        }
        putJsonObject("serverInfo") {
            put("name", name)
            put("version", version)
        }
        if (instructions != null) {
            put("instructions", instructions)
        }
    }

    private fun handleToolsList(auth: AuthContext?): JsonObject = buildJsonObject {
        putJsonArray("tools") {
            for (tool in tools) {
                if (McpExposureGuard.authorize(tool.policy, auth) is McpAccessResult.Allowed) {
                    addJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("inputSchema", tool.inputSchema)
                        put("exposure", tool.policy.exposure.name.lowercase())
                        tool.ui?.let { ui ->
                            putJsonObject("_meta") {
                                putJsonObject("ui") {
                                    put("resourceUri", ui.resourceUri)
                                    putJsonArray("visibility") { ui.visibility.forEach(::add) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleResourcesList(auth: AuthContext?): JsonObject = buildJsonObject {
        putJsonArray("resources") {
            for (resource in resources) {
                if (McpExposureGuard.authorize(resource.policy, auth) is McpAccessResult.Allowed) {
                    addJsonObject {
                        put("uri", resource.uri)
                        put("name", resource.name)
                        put("description", resource.description)
                        put("mimeType", resource.mimeType)
                    }
                }
            }
        }
    }

    private suspend fun handleResourcesRead(
        params: JsonObject,
        context: CloudflareContext?,
        auth: AuthContext?,
    ): JsonObject {
        val uri = params["uri"]?.jsonPrimitive?.contentOrNull
            ?: return McpToolResult.Error("Missing resource URI").toJson()
        val resource = resources.find { it.uri == uri }
            ?: return McpToolResult.Error("Unknown resource: $uri").toJson()
        val access = McpExposureGuard.authorize(resource.policy, auth)
        if (access is McpAccessResult.Denied) {
            return McpToolResult.Error("Access denied (${access.statusCode}): ${access.reason}").toJson()
        }
        val text = runCatchingCancellable {
            resource.read(McpResourceContext(uri, context, (access as McpAccessResult.Allowed).auth))
        }.getOrElse { error ->
            return McpToolResult.Error("Resource read failed: ${error.message}").toJson()
        }
        return buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    put("uri", resource.uri)
                    put("mimeType", resource.mimeType)
                    put("text", text)
                }
            }
        }
    }

    private suspend fun handleToolsCall(
        params: JsonObject,
        context: CloudflareContext?,
        auth: AuthContext?,
        protocolVersion: String,
    ): JsonObject {
        val toolName = params["name"]?.jsonPrimitive?.contentOrNull
            ?: return McpToolResult.Error("Missing tool name").toJson()

        val rawArguments = params["arguments"]
        val arguments = when (rawArguments) {
            null, is JsonNull -> JsonObject(emptyMap())
            is JsonObject -> rawArguments
            else -> return McpToolResult.Error("Invalid tool arguments: expected JSON object").toJson()
        }

        val tool = tools.find { it.name == toolName }
            ?: return McpToolResult.Error("Unknown tool: $toolName").toJson()

        val access = McpExposureGuard.authorize(tool.policy, auth)
        if (access is McpAccessResult.Denied) {
            return McpToolResult.Error("Access denied (${access.statusCode}): ${access.reason}").toJson()
        }

        val result = try {
            val ctx = McpToolContext(arguments, context, (access as McpAccessResult.Allowed).auth, protocolVersion)
            tool.handler(ctx)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            McpToolResult.Error("Tool execution failed: ${error.message}")
        }

        return result.toJson()
    }
}

// ── JSON-RPC Helpers ────────────────────────────────────────────────

private fun jsonRpcError(id: JsonElement?, code: Int, message: String): String =
    jsonRpcErrorObject(id, code, message).toString()

private fun jsonRpcErrorObject(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id ?: JsonNull)
    putJsonObject("error") {
        put("code", code)
        put("message", message)
    }
}

// ── Hono Integration ────────────────────────────────────────────────

fun Hono.mcp(
    path: String,
    server: McpServer,
    gate: RouteGate,
    allowedOrigins: Set<String> = emptySet(),
): Hono {
    val postHandler: (dynamic) -> dynamic = { honoContext ->
        dev.shibasis.reaktor.cloudflare.workerPromise {
            handleMcpPost(honoContext, path, server, gate, allowedOrigins)
        }
    }
    on("POST", path, postHandler.marked(RouteKind.Raw, gate))

    val getHandler: (dynamic) -> dynamic = { honoContext ->
        dev.shibasis.reaktor.cloudflare.workerPromise {
            val origin = requestOrigin(honoContext)
            if (origin != null && origin !in allowedOrigins) {
                return@workerPromise forbiddenOriginResponse()
            }
            val admission = gate.admit(honoContext.req.raw as Any, honoContext.env as Any, "GET", path)
            val refusal = admission.refusal
            if (refusal != null) return@workerPromise refusedResponse(refusal)
            workerResponse(
                body = """{"error":"SSE not supported. Use POST for JSON-RPC."}""",
                status = 405,
                headers = mcpHeaders("application/json", allowedOrigin = origin),
            )
        }
    }
    on("GET", path, getHandler.marked(RouteKind.Raw, gate))

    // OPTIONS for CORS preflight
    on("OPTIONS", path) { honoContext ->
        val origin = requestOrigin(honoContext)
        if (origin == null || origin !in allowedOrigins) {
            forbiddenOriginResponse()
        } else {
            workerResponse(body = "", status = 204, headers = mcpHeaders(allowedOrigin = origin))
        }
    }

    return this
}

private suspend fun handleMcpPost(
    honoContext: dynamic,
    path: String,
    server: McpServer,
    gate: RouteGate,
    allowedOrigins: Set<String>,
): dynamic {
    val origin = requestOrigin(honoContext)
    if (origin != null && origin !in allowedOrigins) return forbiddenOriginResponse()
    val admission = gate.admit(honoContext.req.raw as Any, honoContext.env as Any, "POST", path)
    val refusal = admission.refusal
    if (refusal != null) return refusedResponse(refusal)
    val body = readRequestBody(honoContext)
    val cloudflareContext = CloudflareContext(honoContext.env, honoContext.executionCtx, honoContext)
    val protocolHeader = (honoContext.req.header(MCP_PROTOCOL_HEADER) as? String)
        ?: (honoContext.req.header(MCP_PROTOCOL_HEADER.lowercase()) as? String)
    val response = server.handleRequest(
        body = body,
        context = cloudflareContext,
        auth = admission.caller,
        headerProtocolVersion = protocolHeader,
    )
    return if (response.isBlank()) {
        workerResponse(body = "", status = 202, headers = mcpHeaders(allowedOrigin = origin))
    } else {
        workerResponse(
            body = response,
            status = 200,
            headers = mcpHeaders("application/json", allowedOrigin = origin),
        )
    }
}

private suspend fun readRequestBody(honoContext: dynamic): String = runCatchingCancellable {
    (honoContext.req.text() as kotlin.js.Promise<String>).await()
}.getOrDefault("").ifBlank { "{}" }

private fun requestOrigin(honoContext: dynamic): String? {
    val raw = honoContext.req.header("origin") ?: honoContext.req.header("Origin")
    return (raw as? String)?.trim()?.takeIf { it.isNotEmpty() }
}

private fun forbiddenOriginResponse(): dynamic = workerResponse(
    body = """{"error":"Forbidden origin"}""",
    status = 403,
    headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
)

private fun mcpHeaders(contentType: String? = null, allowedOrigin: String? = null): Map<String, String> = buildMap {
    if (contentType != null) put("Content-Type", contentType)
    if (allowedOrigin != null) {
        put("Access-Control-Allow-Origin", allowedOrigin)
        put("Vary", "Origin")
    }
    put("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
    put("Access-Control-Allow-Headers", "Content-Type, Authorization, Mcp-Session-Id, $MCP_PROTOCOL_HEADER")
    put("Access-Control-Expose-Headers", "Mcp-Session-Id, $MCP_PROTOCOL_HEADER")
}
