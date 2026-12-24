package dev.shibasis.reaktor.google.connect

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.serialization.Serializable

/**
 * Per-subject capability grant scoping which allow-listed Connect operations and OAuth scopes
 * a single subject may invoke until [expiresAtMillis].
 */
@Serializable
data class SubjectCapabilityGrant(
    val service: String,
    val subject: String,
    val grantedOperations: Set<String>,
    val grantedScopes: Set<String>,
    val issuedAtMillis: Long,
    val expiresAtMillis: Long,
    val revoked: Boolean = false,
) {
    init {
        require(service.isNotBlank() && subject.isNotBlank()) { "Subject grant requires service and subject" }
        require(issuedAtMillis > 0L && expiresAtMillis > issuedAtMillis) {
            "Grant expiresAtMillis must exceed issuedAtMillis"
        }
    }

    val key: GrantKey get() = GrantKey(service, subject)

    fun isExpired(nowMillis: Long): Boolean = nowMillis > expiresAtMillis
}

sealed interface CapabilityAccess {
    data class Admitted(val grant: SubjectCapabilityGrant) : CapabilityAccess

    data class Denied(val code: String, val reason: String) : CapabilityAccess
}

/**
 * AEAD-seals and opens [SubjectCapabilityGrant] tokens bound strictly to each [GrantKey]
 * so tokens cannot be replayed across subjects or tampered with in transit/storage.
 */
class SealedCapabilityVault(private val sealer: GrantSealer) {
    suspend fun seal(grant: SubjectCapabilityGrant): String =
        sealer.seal(
            key = grant.key,
            purpose = PURPOSE,
            plain = json.encodeToString(SubjectCapabilityGrant.serializer(), grant),
        )

    suspend fun open(subject: GrantKey, sealedToken: String): SubjectCapabilityGrant? {
        val raw = sealer.open(subject, PURPOSE, sealedToken) ?: return null
        val decoded = runCatchingCancellable {
            json.decodeFromString(SubjectCapabilityGrant.serializer(), raw)
        }.getOrNull() ?: return null
        return decoded.takeIf { it.key == subject }
    }

    suspend fun authorize(
        subject: GrantKey,
        sealedToken: String,
        operationKey: String,
        requiredScopes: Set<String>,
        nowMillis: Long,
    ): CapabilityAccess {
        val grant = open(subject, sealedToken)
            ?: return CapabilityAccess.Denied("invalid_grant", "Sealed grant could not be verified for subject")
        return evaluateGrant(grant, operationKey, requiredScopes, nowMillis)
    }

    companion object {
        private const val PURPOSE = "capability-grant"

        fun evaluateGrant(
            grant: SubjectCapabilityGrant,
            operationKey: String,
            requiredScopes: Set<String>,
            nowMillis: Long,
        ): CapabilityAccess = when {
            grant.revoked ->
                CapabilityAccess.Denied("revoked", "Capability grant has been revoked")

            grant.isExpired(nowMillis) ->
                CapabilityAccess.Denied("expired", "Capability grant expired at ${grant.expiresAtMillis}")

            operationKey !in grant.grantedOperations ->
                CapabilityAccess.Denied("operation_not_granted", "Operation '$operationKey' is not granted")

            requiredScopes.isNotEmpty() && requiredScopes.none { it in grant.grantedScopes } ->
                CapabilityAccess.Denied("scope_missing", "Required OAuth scopes are not present in grant")

            else -> CapabilityAccess.Admitted(grant)
        }
    }
}
