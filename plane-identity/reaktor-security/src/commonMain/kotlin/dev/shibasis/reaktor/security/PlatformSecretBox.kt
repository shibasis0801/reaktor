package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.secrets.KeyHandle
import dev.shibasis.reaktor.secrets.SecretAccessTier
import dev.shibasis.reaktor.secrets.SecretRef

enum class SecretRecordType {
    LocalRootKey,
    MlsDeviceIdentity,
    MlsGroupStateSnapshot,
    KeyPackagePrivateMaterial,
    PendingCommit,
    RecoveryMetadata,
    AttachmentCache
}

data class SecretAccessOptions(
    val requireUserPresence: Boolean = false
) {
    companion object {
        val Default = SecretAccessOptions()
    }
}

@kotlinx.serialization.Serializable
data class SealedSecret(
    val version: Int,
    val algorithm: String,
    val keyAlias: String,
    @kotlinx.serialization.Serializable(with = CompactBytesSerializer::class)
    val nonce: ByteArray,
    @kotlinx.serialization.Serializable(with = CompactBytesSerializer::class)
    val ciphertext: ByteArray,
    val createdAtEpochMs: Long,
) {
    override fun toString(): String = "SealedSecret(version=$version, algorithm=$algorithm, data=[REDACTED])"
}

interface PlatformSecretBox {
    suspend fun seal(
        recordType: SecretRecordType,
        recordId: String,
        plaintext: ByteArray,
        aad: ByteArray,
        options: SecretAccessOptions = SecretAccessOptions.Default
    ): SealedSecret

    suspend fun open(
        recordType: SecretRecordType,
        recordId: String,
        sealed: SealedSecret,
        aad: ByteArray,
        options: SecretAccessOptions = SecretAccessOptions.Default
    ): ByteArray

    suspend fun deleteRoot() {}
}

/** Existing platform boxes provide background custody only. Stronger policies require a dedicated provider. */
fun PlatformSecurity.secretBox(handle: KeyHandle): VersionedSecretBox {
    require(handle.ref.provider == rootProvider) { "Wrong root provider for this platform" }
    require(handle == KeyHandle(handle.ref, SecretAccessTier.AfterFirstUnlock)) {
        "Unsupported root protection"
    }
    handle.ref.generation()
    return VersionedSecretBox(handle, secretBox(handle.vaultKey))
}

/** The alias is authenticated by each platform's record AAD. */
class VersionedSecretBox internal constructor(
    val handle: KeyHandle,
    box: PlatformSecretBox,
) : PlatformSecretBox by box

private fun SecretRef.generation(): Long {
    val number = version.toLongOrNull()
    require(number != null && number > 0 && number.toString() == version) { "Pinned root generation required" }
    return number
}

/**
 * Authenticates under both roots before handing back the replacement. Commit all replacements durably
 * before retiring the old root, so interrupted migrations can retry with the original records.
 */
suspend fun VersionedSecretBox.rotateTo(
    destination: VersionedSecretBox,
    recordType: SecretRecordType,
    recordId: String,
    sealed: SealedSecret,
    aad: ByteArray,
): SealedSecret {
    val previous = handle.ref
    val next = destination.handle.ref
    require(sealed.keyAlias == previous.uri)
    require(previous.version(next.version) == next && next.generation() > previous.generation()) {
        "Rotation requires a newer generation of the same root"
    }
    val plaintext = open(recordType, recordId, sealed, aad)
    try {
        val replacement = destination.seal(recordType, recordId, plaintext, aad)
        check(replacement.keyAlias == next.uri) { "Unexpected replacement root" }
        val verified = destination.open(recordType, recordId, replacement, aad)
        try {
            check(plaintext.contentEquals(verified)) { "Replacement secret did not verify" }
        } finally {
            verified.fill(0)
        }
        return replacement
    } finally {
        plaintext.fill(0)
    }
}
