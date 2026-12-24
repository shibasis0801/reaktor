package dev.shibasis.reaktor.google.connect

import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPolicy
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import kotlinx.serialization.json.JsonObject

/**
 * Allow-listed MCP tool descriptor backed by a concrete Connect operation.
 */
data class ConnectMcpTool(
    val toolName: String,
    val api: String,
    val operation: String,
    val effect: Effect,
    val exposure: McpExposure,
    val requiredScopes: Set<String>,
    val description: String,
) {
    val operationKey: String get() = "$api/$operation"

    val confirmation: ConfirmationMode
        get() = when {
            effect == Effect.Destructive -> ConfirmationMode.Presence
            exposure == McpExposure.Confirm -> ConfirmationMode.Standard
            else -> ConfirmationMode.None
        }

    val dataClassification: DataClassification
        get() = if (api in PERSONAL_APIS) DataClassification.Personal else DataClassification.Internal

    init {
        require(toolName.isNotBlank() && api.isNotBlank() && operation.isNotBlank()) {
            "MCP tool descriptor requires non-blank toolName, api, and operation"
        }
        require(exposure != McpExposure.Read || effect == Effect.ReadOnly || effect == Effect.LiveRead) {
            "McpExposure.Read cannot wrap mutating effect $effect on $toolName"
        }
        require(effect != Effect.Destructive || exposure == McpExposure.Confirm || exposure == McpExposure.Hidden) {
            "Destructive Connect tool '$toolName' requires McpExposure.Confirm or Hidden"
        }
    }

    fun mcpPolicy(tenantId: String? = null, subject: String? = null): McpPolicy = McpPolicy(
        exposure = exposure,
        metadata = OperationMetadata(
            dataClassification = dataClassification,
            confirmation = confirmation,
            purpose = description.takeIf(String::isNotBlank),
        ),
        tenantId = tenantId,
        subject = subject,
        callers = Callers.SignedIn,
    )

    companion object {
        private val PERSONAL_APIS = setOf("calendar", "drive", "docs", "sheets", "gmail")
    }
}

/**
 * Principal-scoped Connect MCP invocation request binding authenticated caller identity,
 * capability grant, arguments, timestamp, and exposure ceiling.
 */
data class ConnectInvocationRequest(
    val toolName: String,
    val principal: McpPrincipal,
    val grant: SubjectCapabilityGrant,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val nowMillis: Long,
    val maxExposure: McpExposure = McpExposure.Confirm,
)

/**
 * Provider-neutral allow-list catalog enforcing MCP exposure ceilings, per-subject capability
 * grants, OAuth scope boundaries, and principal-aware [McpPolicy] authorization.
 */
interface ConnectCatalog {
    val providerId: String
    val allTools: List<ConnectMcpTool>

    fun lookup(toolName: String): ConnectMcpTool?

    fun lookupByOperation(api: String, operation: String): ConnectMcpTool?

    fun isAllowed(api: String, operation: String): Boolean

    fun filterForGrant(
        grant: SubjectCapabilityGrant,
        nowMillis: Long,
        maxExposure: McpExposure = McpExposure.Read,
    ): List<ConnectMcpTool> {
        if (grant.revoked || grant.isExpired(nowMillis)) return emptyList()
        return allTools.filter { tool ->
            exposureRank(tool.exposure) <= exposureRank(maxExposure) &&
                tool.operationKey in grant.grantedOperations &&
                tool.requiredScopes.any { it in grant.grantedScopes }
        }
    }

    fun filterForPrincipal(
        principal: McpPrincipal,
        grant: SubjectCapabilityGrant,
        nowMillis: Long,
        maxExposure: McpExposure = McpExposure.Read,
    ): List<ConnectMcpTool> {
        if (!matchesPrincipal(principal, grant)) return emptyList()
        return filterForGrant(grant, nowMillis, maxExposure).filter { tool ->
            tool.mcpPolicy(grant.service, grant.subject).visibleTo(principal)
        }
    }

    fun evaluateInvocation(
        toolName: String,
        grant: SubjectCapabilityGrant,
        nowMillis: Long,
        maxExposure: McpExposure = McpExposure.Confirm,
    ): CapabilityAccess {
        val tool = lookup(toolName)
            ?: return CapabilityAccess.Denied("tool_not_allowlisted", "Tool '$toolName' is not in $providerId catalog")
        if (exposureRank(tool.exposure) > exposureRank(maxExposure)) {
            return CapabilityAccess.Denied(
                code = "exposure_exceeded",
                reason = "Tool '$toolName' requires ${tool.exposure} exposure (max allowed: $maxExposure)",
            )
        }
        return SealedCapabilityVault.evaluateGrant(grant, tool.operationKey, tool.requiredScopes, nowMillis)
    }

    fun evaluateForPrincipal(
        request: ConnectInvocationRequest,
        confirmation: McpConfirmation? = null,
    ): CapabilityAccess {
        val tool = lookup(request.toolName) ?: return CapabilityAccess.Denied(
            "tool_not_allowlisted",
            "Tool '${request.toolName}' is not in $providerId catalog",
        )
        return evaluateToolForPrincipal(tool, request, confirmation)
    }
}

private fun evaluateToolForPrincipal(
    tool: ConnectMcpTool,
    request: ConnectInvocationRequest,
    confirmation: McpConfirmation?,
): CapabilityAccess {
    val precheck = precheckToolAccess(tool, request)
    if (precheck != null) return precheck
    val grantAccess = SealedCapabilityVault.evaluateGrant(
        request.grant,
        tool.operationKey,
        tool.requiredScopes,
        request.nowMillis,
    )
    if (grantAccess !is CapabilityAccess.Admitted) return grantAccess
    val policy = tool.mcpPolicy(request.grant.service, request.grant.subject)
    return if (policy.canInvoke(request.principal, tool.toolName, request.arguments, confirmation)) {
        grantAccess
    } else {
        CapabilityAccess.Denied(
            code = "confirmation_required",
            reason = "Tool '${tool.toolName}' requires ${tool.confirmation} confirmation",
        )
    }
}

private fun precheckToolAccess(
    tool: ConnectMcpTool,
    request: ConnectInvocationRequest,
): CapabilityAccess.Denied? {
    val policy = tool.mcpPolicy(request.grant.service, request.grant.subject)
    return when {
        exposureRank(tool.exposure) > exposureRank(request.maxExposure) -> CapabilityAccess.Denied(
            code = "exposure_exceeded",
            reason = "Tool '${tool.toolName}' requires ${tool.exposure} exposure (max allowed: ${request.maxExposure})",
        )

        !matchesPrincipal(request.principal, request.grant) -> CapabilityAccess.Denied(
            code = "principal_mismatch",
            reason = "Authenticated principal does not match capability grant subject",
        )

        !policy.visibleTo(request.principal) -> CapabilityAccess.Denied(
            code = "policy_denied",
            reason = "Principal lacks classification or access policy for '${tool.toolName}'",
        )

        !policy.acceptsArguments(request.arguments) -> CapabilityAccess.Denied(
            code = "tenant_argument_mismatch",
            reason = "Tool arguments conflict with authenticated tenant '${request.grant.service}'",
        )

        else -> null
    }
}

private fun matchesPrincipal(principal: McpPrincipal, grant: SubjectCapabilityGrant): Boolean =
    principal.tenantId == grant.service && principal.subject == grant.subject

private fun exposureRank(exposure: McpExposure): Int = when (exposure) {
    McpExposure.Hidden -> 0
    McpExposure.Read -> 1
    McpExposure.Act -> 2
    McpExposure.Confirm -> 3
}

/**
 * Explicit allow-list of Google Connect operations exposed to MCP agents, enforcing exposure ceilings,
 * per-subject capability grants, principal-aware [McpPolicy], and OAuth scope boundaries.
 */
object ConnectMcpCatalog : ConnectCatalog {
    override val providerId: String = "google"

    private val tools: List<ConnectMcpTool> = listOf(
        readTool("google.calendar.list", "calendar", "calendarList.list", "List visible calendars"),
        readTool("google.calendar.events.list", "calendar", "events.list", "List events in a calendar"),
        readTool("google.calendar.events.get", "calendar", "events.get", "Fetch one calendar event"),
        readTool("google.calendar.freebusy", "calendar", "freebusy.query", "Query calendar availability windows"),
        confirmTool(
            "google.calendar.events.create",
            "calendar",
            "events.insert",
            Effect.ProductionReversibleWrite,
            "Create a calendar event",
        ),
        confirmTool(
            "google.calendar.events.delete",
            "calendar",
            "events.delete",
            Effect.Destructive,
            "Delete a calendar event",
        ),
        readTool("google.drive.files.list", "drive", "files.list", "Search files in Drive"),
        readTool("google.drive.files.get", "drive", "files.get", "Read Drive file metadata"),
        readTool("google.drive.files.export", "drive", "files.export", "Export text content from a Drive file"),
        readTool("google.docs.get", "docs", "documents.get", "Read a Google Docs document"),
        confirmTool(
            "google.docs.batch_update",
            "docs",
            "documents.batchUpdate",
            Effect.ProductionReversibleWrite,
            "Apply a revision-checked batchUpdate to a Google Docs document",
        ),
        readTool("google.sheets.get", "sheets", "spreadsheets.get", "Inspect spreadsheet metadata"),
        readTool("google.sheets.values.get", "sheets", "values.get", "Read values from a spreadsheet range"),
        readTool("google.gmail.messages.list", "gmail", "messages.list", "List Gmail message headers"),
        readTool("google.gmail.messages.get", "gmail", "messages.get", "Read one Gmail message"),
        readTool("google.gmail.labels.list", "gmail", "labels.list", "List Gmail labels"),
        readTool("google.youtube.playlists.list", "youtube", "playlists.list", "List YouTube playlists"),
    )

    private val byToolName: Map<String, ConnectMcpTool> = tools.associateBy { it.toolName }
    private val byOperationKey: Map<String, ConnectMcpTool> = tools.associateBy { it.operationKey }

    override val allTools: List<ConnectMcpTool> get() = tools

    override fun lookup(toolName: String): ConnectMcpTool? = byToolName[toolName]

    override fun lookupByOperation(api: String, operation: String): ConnectMcpTool? = byOperationKey["$api/$operation"]

    override fun isAllowed(api: String, operation: String): Boolean = "$api/$operation" in byOperationKey

    private fun readTool(toolName: String, api: String, operation: String, description: String): ConnectMcpTool {
        val op = requireNotNull(GoogleOperations["$api/$operation"]) { "Missing Connect operation '$api/$operation'" }
        return ConnectMcpTool(
            toolName = toolName,
            api = api,
            operation = operation,
            effect = Effect.LiveRead,
            exposure = McpExposure.Read,
            requiredScopes = op.scopes,
            description = description,
        )
    }

    private fun confirmTool(
        toolName: String,
        api: String,
        operation: String,
        effect: Effect,
        description: String,
    ): ConnectMcpTool {
        val op = requireNotNull(GoogleOperations["$api/$operation"]) { "Missing Connect operation '$api/$operation'" }
        return ConnectMcpTool(
            toolName = toolName,
            api = api,
            operation = operation,
            effect = effect,
            exposure = McpExposure.Confirm,
            requiredScopes = op.scopes,
            description = description,
        )
    }
}
