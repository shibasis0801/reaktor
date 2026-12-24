package dev.shibasis.reaktor.google.connect

import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.time.Clock

@Serializable
data class ConnectGrantSummary(
    val providerId: String,
    val account: String?,
    val accountId: String,
    val scopes: List<String>,
    val grantedAt: Long,
)

@Serializable
sealed interface ConnectCallResult {
    @Serializable
    data class Done(val json: String) : ConnectCallResult

    @Serializable
    data class Denied(val code: String, val reason: String) : ConnectCallResult

    @Serializable
    data object UnknownOperation : ConnectCallResult

    @Serializable
    data object NoGrant : ConnectCallResult

    @Serializable
    data class ScopeMissing(val anyOf: Set<String>) : ConnectCallResult

    @Serializable
    data object Revoked : ConnectCallResult

    @Serializable
    data class Invalid(val message: String) : ConnectCallResult

    @Serializable
    data class Failed(val status: Int, val reason: String, val message: String) : ConnectCallResult
}

/**
 * Provider-neutral Connect contract unifying OAuth consent, subject-scoped capability issuance,
 * and allow-listed operation invocation across external service providers.
 */
interface ConnectProvider {
    val providerId: String
    val catalog: ConnectCatalog

    suspend fun authorize(
        key: GrantKey,
        scopes: List<String>,
        returnUrl: String,
        loginHint: String? = null,
    ): String

    suspend fun grant(key: GrantKey): ConnectGrantSummary?

    suspend fun revoke(key: GrantKey): Boolean?

    suspend fun issueCapabilityGrant(
        key: GrantKey,
        requestedOperations: Set<String>,
        ttlMillis: Long = DEFAULT_CAPABILITY_TTL_MILLIS,
    ): SubjectCapabilityGrant?

    suspend fun invoke(
        key: GrantKey,
        api: String,
        operation: String,
        parameters: JsonObject,
    ): ConnectCallResult

    companion object {
        const val DEFAULT_CAPABILITY_TTL_MILLIS: Long = 15L * 60L * 1000L
        const val MAX_CAPABILITY_TTL_MILLIS: Long = 24L * 60L * 60L * 1000L
    }
}

/**
 * Adapts [GoogleConnector] to the generalized [ConnectProvider] contract, intersecting issued
 * capability grants strictly against both [ConnectMcpCatalog] and the subject's active OAuth scopes.
 */
class ConnectGoogleProvider(
    private val connector: GoogleConnector,
    private val clock: Clock = Clock.systemUTC(),
    override val catalog: ConnectCatalog = ConnectMcpCatalog,
) : ConnectProvider {
    override val providerId: String get() = catalog.providerId

    override suspend fun authorize(
        key: GrantKey,
        scopes: List<String>,
        returnUrl: String,
        loginHint: String?,
    ): String = connector.begin(key, scopes, returnUrl, loginHint)

    override suspend fun grant(key: GrantKey): ConnectGrantSummary? =
        connector.grant(key)?.let { view ->
            ConnectGrantSummary(
                providerId = providerId,
                account = view.account,
                accountId = view.accountId,
                scopes = view.scopes,
                grantedAt = view.grantedAt,
            )
        }

    override suspend fun revoke(key: GrantKey): Boolean? = connector.revoke(key)

    override suspend fun issueCapabilityGrant(
        key: GrantKey,
        requestedOperations: Set<String>,
        ttlMillis: Long,
    ): SubjectCapabilityGrant? {
        require(ttlMillis in 1L..ConnectProvider.MAX_CAPABILITY_TTL_MILLIS) {
            "Capability TTL must be between 1ms and ${ConnectProvider.MAX_CAPABILITY_TTL_MILLIS}ms"
        }
        val active = connector.grant(key) ?: return null
        val activeScopes = active.scopes.toSet()
        val admittedTools = catalog.allTools.filter { tool ->
            tool.operationKey in requestedOperations &&
                tool.requiredScopes.any { it in activeScopes }
        }
        if (admittedTools.isEmpty()) return null
        val issuedScopes = admittedTools
            .flatMap { it.requiredScopes }
            .filterTo(LinkedHashSet()) { it in activeScopes }
        val now = clock.millis()
        return SubjectCapabilityGrant(
            service = key.service,
            subject = key.subject,
            grantedOperations = admittedTools.mapTo(LinkedHashSet()) { it.operationKey },
            grantedScopes = issuedScopes,
            issuedAtMillis = now,
            expiresAtMillis = now + ttlMillis,
        )
    }

    override suspend fun invoke(
        key: GrantKey,
        api: String,
        operation: String,
        parameters: JsonObject,
    ): ConnectCallResult = toConnectCallResult(connector.call(key, api, operation, parameters))
}

data class ConnectBrokerRequest(
    val toolName: String,
    val principal: McpPrincipal,
    val sealedToken: String,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val nowMillis: Long,
    val maxExposure: McpExposure = McpExposure.Confirm,
)

/**
 * Executes allow-listed Connect MCP tools through [SealedCapabilityVault], principal-aware
 * [ConnectCatalog] policy evaluation, and [ConnectProvider].
 */
class ConnectToolBroker(
    private val provider: ConnectProvider,
    private val vault: SealedCapabilityVault,
) {
    suspend fun issueSealedGrant(
        key: GrantKey,
        requestedOperations: Set<String>,
        ttlMillis: Long = ConnectProvider.DEFAULT_CAPABILITY_TTL_MILLIS,
    ): String? = provider.issueCapabilityGrant(key, requestedOperations, ttlMillis)?.let { vault.seal(it) }

    suspend fun listTools(
        principal: McpPrincipal,
        sealedToken: String,
        nowMillis: Long,
        maxExposure: McpExposure = McpExposure.Read,
    ): List<ConnectMcpTool> {
        val key = principal.toGrantKey() ?: return emptyList()
        val grant = vault.open(key, sealedToken) ?: return emptyList()
        return provider.catalog.filterForPrincipal(principal, grant, nowMillis, maxExposure)
    }

    suspend fun execute(
        request: ConnectBrokerRequest,
        confirmation: McpConfirmation? = null,
    ): ConnectCallResult {
        val key = request.principal.toGrantKey() ?: return ConnectCallResult.Denied(
            code = "unauthenticated",
            reason = "Authenticated principal with tenantId and subject is required",
        )
        val grant = vault.open(key, request.sealedToken) ?: return ConnectCallResult.Denied(
            code = "invalid_grant",
            reason = "Sealed grant could not be verified for subject",
        )
        val evaluation = provider.catalog.evaluateForPrincipal(
            request = ConnectInvocationRequest(
                toolName = request.toolName,
                principal = request.principal,
                grant = grant,
                arguments = request.arguments,
                nowMillis = request.nowMillis,
                maxExposure = request.maxExposure,
            ),
            confirmation = confirmation,
        )
        if (evaluation is CapabilityAccess.Denied) {
            return ConnectCallResult.Denied(evaluation.code, evaluation.reason)
        }
        val tool = provider.catalog.lookup(request.toolName) ?: return ConnectCallResult.UnknownOperation
        return provider.invoke(key, tool.api, tool.operation, request.arguments)
    }
}

private fun McpPrincipal.toGrantKey(): GrantKey? {
    val tenant = tenantId?.takeIf(String::isNotBlank) ?: return null
    val sub = subject?.takeIf(String::isNotBlank) ?: return null
    return GrantKey(tenant, sub)
}

private fun toConnectCallResult(call: GoogleCall): ConnectCallResult = when (call) {
    is GoogleCall.Done -> ConnectCallResult.Done(call.json)
    GoogleCall.UnknownOperation -> ConnectCallResult.UnknownOperation
    GoogleCall.NoGrant -> ConnectCallResult.NoGrant
    is GoogleCall.ScopeMissing -> ConnectCallResult.ScopeMissing(call.anyOf)
    GoogleCall.Revoked -> ConnectCallResult.Revoked
    is GoogleCall.Invalid -> ConnectCallResult.Invalid(call.message)
    is GoogleCall.Failed -> ConnectCallResult.Failed(call.status, call.reason, call.message)
}
