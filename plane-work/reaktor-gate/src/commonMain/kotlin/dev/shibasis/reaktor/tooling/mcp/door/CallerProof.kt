package dev.shibasis.reaktor.tooling.mcp.door

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A presence claim becomes authoritative after the host verifies its origin and request binding. */
@Serializable
sealed interface CallerProof {
    @Serializable
    @SerialName("unsigned-agent")
    data object UnsignedAgent : CallerProof

    @Serializable
    @SerialName("local-user-click")
    data class LocalUserClick(
        val principalId: String,
        val bindingDigest: String,
        val eventId: String,
    ) : CallerProof

    @Serializable
    @SerialName("desktop-touch-id-es256")
    data class DesktopTouchId(val attestation: PresenceAttestation) : CallerProof

    @Serializable
    @SerialName("mobile-biometric-es256")
    data class MobileBiometric(
        val modality: MobileBiometricKind,
        val attestation: PresenceAttestation,
    ) : CallerProof
}

@Serializable
enum class MobileBiometricKind { FaceId, TouchId }

/** ES256 signatures cover the host-issued nonce and binding. The host pins the hardware key. */
@Serializable
data class PresenceAttestation(
    val principalId: String,
    val keyId: String,
    val bindingDigest: String,
    val nonce: String,
    val signature: String,
    val attestedAtEpochMillis: Long,
)

/** Verifies trusted UI events or an enrolled hardware key, including nonce freshness and replay protection. */
fun interface PresenceVerifier {
    suspend fun verify(proof: CallerProof, bindingDigest: String): Boolean
}

internal fun CallerProof.bindingDigest(): String? = when (this) {
    CallerProof.UnsignedAgent -> null
    is CallerProof.LocalUserClick -> bindingDigest
    is CallerProof.DesktopTouchId -> attestation.bindingDigest
    is CallerProof.MobileBiometric -> attestation.bindingDigest
}

internal fun CallerProof.kind(): CallerProofKind = when (this) {
    CallerProof.UnsignedAgent -> CallerProofKind.UnsignedAgent
    is CallerProof.LocalUserClick -> CallerProofKind.LocalUserClick
    is CallerProof.DesktopTouchId -> CallerProofKind.DesktopTouchId
    is CallerProof.MobileBiometric -> CallerProofKind.MobileBiometric
}
