package dev.shibasis.reaktor.service.contract.mcp

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.PrincipalKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Authenticated by the host. A request's arguments, capabilities and metadata cannot grant authority. */
class McpPrincipal(
    val kind: PrincipalKind = PrincipalKind.Anonymous,
    val tenantId: String? = null,
    permissions: Set<String> = emptySet(),
    classifications: Set<DataClassification> = emptySet(),
    val subject: String? = null,
) {
    private val grants = permissions.toSet()
    private val readable = classifications.toSet()
    private val authenticated = kind != PrincipalKind.Anonymous

    init {
        require(tenantId == null || tenantId.isNotBlank())
        require(subject == null || subject.isNotBlank())
        require(authenticated || (tenantId == null && subject == null && grants.isEmpty() && readable.isEmpty()))
    }

    internal fun admits(callers: Callers?): Boolean = when (callers) {
        null, Callers.Everyone -> true
        Callers.SignedIn -> authenticated
        is Callers.Holding -> authenticated && callers.permission in grants
    }

    internal fun admits(metadata: OperationMetadata): Boolean {
        val required = metadata.principal
        if (required != null && required != PrincipalKind.Anonymous && required != kind) return false
        if (metadata.permission != null && metadata.permission !in grants) return false
        val classification = metadata.dataClassification ?: return true
        return classification == DataClassification.Public || classification in readable
    }
}

/** The host must consume a fresh approval bound to this principal, operation, mode and exact arguments. */
fun interface McpConfirmation {
    fun consume(principal: McpPrincipal, name: String, mode: ConfirmationMode, arguments: JsonObject): Boolean
}

/** Explicit registration is the legacy public surface. Service projections supply their declared exposure. */
data class McpPolicy(
    val exposure: McpExposure = McpExposure.Read,
    val metadata: OperationMetadata = OperationMetadata(),
    val tenantId: String? = null,
    val subject: String? = null,
    val callers: Callers? = null,
) {
    init {
        require(tenantId == null || tenantId.isNotBlank())
        require(subject == null || subject.isNotBlank())
        require(exposure != McpExposure.Confirm || metadata.confirmation != ConfirmationMode.None)
    }

    val confirmation: ConfirmationMode
        get() = metadata.confirmation ?: if (exposure == McpExposure.Confirm) {
            ConfirmationMode.Standard
        } else {
            ConfirmationMode.None
        }

    fun visibleTo(principal: McpPrincipal): Boolean =
        exposure != McpExposure.Hidden &&
            (tenantId == null || tenantId == principal.tenantId) &&
            (subject == null || subject == principal.subject) &&
            principal.admits(callers) && principal.admits(metadata)

    fun readableBy(principal: McpPrincipal): Boolean =
        visibleTo(principal) && confirmation == ConfirmationMode.None

    fun acceptsArguments(arguments: JsonObject): Boolean =
        tenantId == null || matchesTenant(arguments, tenantId)

    fun canInvoke(
        principal: McpPrincipal,
        name: String,
        arguments: JsonObject,
        verifier: McpConfirmation?,
    ): Boolean {
        if (!visibleTo(principal) || !acceptsArguments(arguments)) return false
        if (confirmation == ConfirmationMode.None) return true
        return runCatchingCancellable {
            verifier?.consume(principal, name, confirmation, arguments) == true
        }.getOrDefault(false)
    }
}

/** Treat explicit tenant selectors as constraints, never as the source of the tenant. */
fun matchesTenant(arguments: JsonObject, tenantId: String): Boolean =
    listOf("tenant", "tenantId", "tenant_id").all { key ->
        key !in arguments || arguments[key] == JsonPrimitive(tenantId)
    }
