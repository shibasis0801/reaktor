package dev.shibasis.reaktor.cloudflare.mcp

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDecision
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.auth.kernel.LocalAuthorizer
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPolicy
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import dev.shibasis.reaktor.service.contract.mcp.matchesTenant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import dev.shibasis.reaktor.service.contract.PrincipalKind as ContractKind

const val MCP_PROTOCOL_VERSION_LATEST: String = "2026-07-28"
const val MCP_PROTOCOL_HEADER: String = "MCP-Protocol-Version"

val SUPPORTED_MCP_PROTOCOL_VERSIONS: List<String> = listOf(
    MCP_PROTOCOL_VERSION_LATEST,
    "2025-11-25",
    "2025-06-18",
)

object McpProtocolNegotiator {
    fun negotiate(requestedVersion: String?): String {
        val candidate = requestedVersion?.trim()?.takeIf { it.isNotEmpty() } ?: return MCP_PROTOCOL_VERSION_LATEST
        return if (candidate in SUPPORTED_MCP_PROTOCOL_VERSIONS) candidate else MCP_PROTOCOL_VERSION_LATEST
    }

    fun isSupported(version: String?): Boolean = version?.trim() in SUPPORTED_MCP_PROTOCOL_VERSIONS
}

@Serializable
enum class McpExposure {
    PUBLIC,
    AUTHENTICATED,
    TENANT_SCOPED,
    INTERNAL,
}

data class McpToolPolicy(
    val exposure: McpExposure = McpExposure.AUTHENTICATED,
    val requiredCapability: String? = null,
    val allowDelegation: Boolean = false,
    val contract: McpPolicy = McpPolicy(),
) {
    init {
        require(requiredCapability == null || requiredCapability.isNotBlank())
    }

    internal val required = setOfNotNull(
        requiredCapability, contract.metadata.permission, (contract.callers as? Callers.Holding)?.permission,
    )
}

sealed interface McpAccessResult {
    data class Allowed(val auth: AuthContext?, val principal: McpPrincipal) : McpAccessResult
    data class Denied(val statusCode: Int, val reason: String) : McpAccessResult
}

object McpExposureGuard {
    fun authorize(
        policy: McpToolPolicy,
        auth: AuthContext?,
        classifications: (AuthContext) -> Set<DataClassification> = { emptySet() },
    ): McpAccessResult {
        if (auth == null || auth.method == AuthMethod.ANONYMOUS || auth.principal.id.isBlank()) {
            val anonymous = McpPrincipal()
            return if (policy.exposure == McpExposure.PUBLIC && policy.required.isEmpty() &&
                policy.contract.visibleTo(anonymous)
            ) {
                McpAccessResult.Allowed(null, anonymous)
            } else {
                McpAccessResult.Denied(401, "Authentication required")
            }
        }
        if (policy.exposure == McpExposure.TENANT_SCOPED && auth.tenantId.isNullOrBlank()) {
            return McpAccessResult.Denied(403, "Tenant context required")
        }
        return when (val decision = LocalAuthorizer.authorize(auth, buildRequirement(policy))) {
            is AuthDecision.Allow -> project(policy, decision.context, classifications)
            is AuthDecision.Deny -> McpAccessResult.Denied(decision.statusCode, decision.safeMessage)
        }
    }

    private fun project(
        policy: McpToolPolicy,
        auth: AuthContext,
        classifications: (AuthContext) -> Set<DataClassification>,
    ): McpAccessResult {
        val kind = when (auth.principal.kind) {
            PrincipalKind.USER -> ContractKind.Operator
            PrincipalKind.SERVICE -> ContractKind.Service
            PrincipalKind.AGENT -> ContractKind.Agent
            PrincipalKind.DEVICE, PrincipalKind.ACTOR -> null
        }
        // A device can use ordinary device-enabled tools, but cannot assume a service or operator identity.
        val principal = if (kind == null) McpPrincipal() else McpPrincipal(
            kind, auth.tenantId?.takeIf(String::isNotBlank), policy.required, classifications(auth), auth.principal.id,
        )
        return if (policy.contract.visibleTo(principal)) McpAccessResult.Allowed(auth, principal)
        else McpAccessResult.Denied(403, "Access denied")
    }

    private fun buildRequirement(policy: McpToolPolicy): AuthRequirement {
        val base = AuthRequirement(permissions = policy.required.map { PermissionRef(name = it) }.toSet())
        val withKinds = when (policy.exposure) {
            McpExposure.INTERNAL -> base.forKinds(PrincipalKind.SERVICE, PrincipalKind.AGENT)

            McpExposure.PUBLIC, McpExposure.AUTHENTICATED, McpExposure.TENANT_SCOPED -> base.forKinds(
                PrincipalKind.USER,
                PrincipalKind.SERVICE,
                PrincipalKind.AGENT,
                PrincipalKind.DEVICE,
            )
        }
        return if (policy.allowDelegation) withKinds.allowDelegatedActor() else withKinds
    }
}

sealed interface McpCallOutcome {
    data class Text(val text: String) : McpCallOutcome
    data class Error(val message: String) : McpCallOutcome

    fun toJson(): JsonObject = when (this) {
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
                    put("text", message)
                }
            }
            put("isError", true)
        }
    }
}

data class McpInvocation(
    val arguments: JsonObject,
    val auth: AuthContext?,
    val protocolVersion: String,
)

data class McpToolRegistration(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val policy: McpToolPolicy = McpToolPolicy(),
    val outputSchema: JsonObject? = null,
    val handler: suspend (McpInvocation) -> McpCallOutcome,
)

/**
 * Portable MCP 2026-07-28 JSON-RPC dispatcher enforcing [McpExposure] and propagating [AuthContext].
 */
class WorkerMcpDispatcher(
    private val serverName: String,
    private val serverVersion: String,
    private val instructions: String? = null,
    private val classifications: (AuthContext) -> Set<DataClassification> = { emptySet() },
    private val confirmation: McpConfirmation? = null,
) {
    private val tools = mutableListOf<McpToolRegistration>()

    fun register(tool: McpToolRegistration) {
        require(tools.none { it.name == tool.name }) { "Duplicate MCP tool" }
        tools += tool
    }

    suspend fun handleRequest(
        body: String,
        auth: AuthContext? = null,
        headerProtocolVersion: String? = null,
    ): String {
        val element = runCatchingCancellable { json.parseToJsonElement(body) }.getOrElse {
            return errorResponse(null, -32700, "Parse error: ${it.message}")
        }
        if (element is JsonArray) return handleBatch(element, auth, headerProtocolVersion)
        val requestObject = element as? JsonObject
            ?: return errorResponse(null, -32600, "Invalid request: expected JSON object")
        return handleSingle(requestObject, auth, headerProtocolVersion)?.toString().orEmpty()
    }

    private suspend fun handleBatch(
        array: JsonArray,
        auth: AuthContext?,
        headerProtocolVersion: String?,
    ): String {
        if (array.isEmpty()) return errorResponse(null, -32600, "Invalid request: empty batch")
        val responses = array.mapNotNull { item ->
            val obj = item as? JsonObject
                ?: return@mapNotNull errorObject(null, -32600, "Invalid request: expected JSON object")
            handleSingle(obj, auth, headerProtocolVersion)
        }
        return if (responses.isEmpty()) "" else JsonArray(responses).toString()
    }

    private suspend fun handleSingle(
        request: JsonObject,
        auth: AuthContext?,
        headerProtocolVersion: String?,
    ): JsonObject? {
        val id = request["id"]
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: return errorObject(id, -32600, "Invalid request: missing method")
        val params = parseParamsObject(request["params"])
            ?: return errorObject(id, -32600, "Invalid request: params must be a JSON object")
        if (id == null || id is JsonNull) return null
        val protocolVersion = McpProtocolNegotiator.negotiate(
            params["protocolVersion"]?.jsonPrimitive?.contentOrNull ?: headerProtocolVersion,
        )
        val result = dispatchMethod(method, params, auth, protocolVersion)
            ?: return errorObject(id, -32601, "Method not found: $method")
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
    }

    private fun parseParamsObject(rawParams: JsonElement?): JsonObject? = when (rawParams) {
        null, is JsonNull -> JsonObject(emptyMap())
        is JsonObject -> rawParams
        else -> null
    }

    private suspend fun dispatchMethod(
        method: String,
        params: JsonObject,
        auth: AuthContext?,
        protocolVersion: String,
    ): JsonObject? = when (method) {
        "initialize" -> buildInitialize(protocolVersion)
        "tools/list" -> buildToolsList(auth)
        "tools/call" -> executeTool(params, auth, protocolVersion)
        "ping" -> buildJsonObject {}
        else -> null
    }

    private fun buildInitialize(negotiatedVersion: String): JsonObject = buildJsonObject {
        put("protocolVersion", negotiatedVersion)
        putJsonArray("supportedVersions") { SUPPORTED_MCP_PROTOCOL_VERSIONS.forEach(::add) }
        putJsonObject("capabilities") {
            putJsonObject("tools") { put("listChanged", false) }
        }
        putJsonObject("serverInfo") {
            put("name", serverName)
            put("version", serverVersion)
        }
        if (instructions != null) put("instructions", instructions)
    }

    private fun buildToolsList(auth: AuthContext?): JsonObject = buildJsonObject {
        putJsonArray("tools") {
            for (tool in tools) {
                if (McpExposureGuard.authorize(tool.policy, auth, classifications) is McpAccessResult.Allowed) {
                    addJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("inputSchema", tool.inputSchema)
                        tool.outputSchema?.let { put("outputSchema", it) }
                        put("exposure", tool.policy.exposure.name.lowercase())
                    }
                }
            }
        }
    }

    private suspend fun executeTool(
        params: JsonObject,
        auth: AuthContext?,
        protocolVersion: String,
    ): JsonObject {
        val toolName = params["name"]?.jsonPrimitive?.contentOrNull
            ?: return McpCallOutcome.Error("Missing tool name").toJson()
        val rawArguments = params["arguments"]
        val arguments = when (rawArguments) {
            null, is JsonNull -> JsonObject(emptyMap())
            is JsonObject -> rawArguments
            else -> return McpCallOutcome.Error("Invalid tool arguments: expected JSON object").toJson()
        }
        val tool = tools.firstOrNull { it.name == toolName }
            ?: return McpCallOutcome.Error("Unknown tool: $toolName").toJson()
        val access = McpExposureGuard.authorize(tool.policy, auth, classifications)
        if (access !is McpAccessResult.Allowed) return McpCallOutcome.Error("Unknown tool: $toolName").toJson()
        if (tool.policy.exposure == McpExposure.TENANT_SCOPED &&
            !matchesTenant(arguments, requireNotNull(access.auth?.tenantId))
        ) return McpCallOutcome.Error("Tenant access denied").toJson()
        if (!tool.policy.contract.canInvoke(access.principal, toolName, arguments, confirmation)) {
            return McpCallOutcome.Error("Authorization or confirmation required").toJson()
        }
        return runCatchingCancellable {
            tool.handler(McpInvocation(arguments, access.auth, protocolVersion))
        }.getOrElse {
            McpCallOutcome.Error("Tool execution failed")
        }.toJson()
    }

    private fun errorResponse(id: JsonElement?, code: Int, message: String): String =
        errorObject(id, code, message).toString()

    private fun errorObject(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }
}
