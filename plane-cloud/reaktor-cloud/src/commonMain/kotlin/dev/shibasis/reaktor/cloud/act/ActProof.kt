package dev.shibasis.reaktor.cloud.act

import kotlinx.serialization.Serializable

/** The one provider account an act lands in. [credential] names where the credential comes from, never its value. */
@Serializable
data class ActScope(
    val tenant: String,
    val provider: String,
    val account: String,
    val credential: String,
    val grants: List<String>,
)

/**
 * Who asked for an act, where it lands and the exact plan it carries out.
 *
 * [operationDigest] covers every field except [recordedAtMillis], so two proofs share a digest exactly when they
 * describe the same caller doing the same act to the same target under the same plan.
 */
@Serializable
data class ActProof(
    val operation: String,
    val target: String,
    val planDigest: String,
    val scope: ActScope,
    val callerPrincipal: String? = null,
    val callerSeat: String? = null,
    val proofOrigin: String,
    val proofBindingDigest: String? = null,
    val requestId: String? = null,
    val operationDigest: String = "",
    val recordedAtMillis: Long = 0,
)
