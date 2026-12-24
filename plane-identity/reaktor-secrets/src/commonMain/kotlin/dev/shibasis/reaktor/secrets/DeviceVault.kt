package dev.shibasis.reaktor.secrets

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.serialization.Serializable

/**
 * Multi-key credential record stored in an OS credential manager or encrypted private vault.
 * Implementations must never log secret values.
 */
@Serializable
data class CredentialRecord(
    val id: String,
    val label: String,
    val username: String,
    val password: String,
    val url: String = "",
    val notes: String = "",
    val updatedAtMillis: Long = 0L,
) {
    fun passwordSecret(): Secret<String> = Secret(password)

    override fun toString(): String =
        "CredentialRecord(${Secret.REDACTED})"
}

@Serializable
data class SealedVaultEntry(
    val ivBase64: String,
    val ciphertextBase64: String,
    val updatedAtMillis: Long = 0L,
)

@Serializable
data class EncryptedVaultEnvelope(
    val version: Int = FORMAT_VERSION,
    val entries: Map<String, SealedVaultEntry> = emptyMap(),
) {
    companion object {
        const val FORMAT_VERSION = 1
    }
}

/**
 * Cross-platform OS-backed multi-key credential store (macOS Keychain, Android Keystore, iOS Keychain).
 */
interface DeviceVault {
    val backendName: String

    suspend fun read(key: String): ByteArray?

    suspend fun write(key: String, value: ByteArray)

    suspend fun delete(key: String)

    suspend fun keys(): Set<String>
}

class MemoryDeviceVault(override val backendName: String = "In-memory session vault") : DeviceVault {
    private val entries = LinkedHashMap<String, ByteArray>()

    override suspend fun read(key: String): ByteArray? = entries[key]?.copyOf()

    override suspend fun write(key: String, value: ByteArray) {
        require(key.isNotBlank()) { "Vault key must not be blank." }
        entries.put(key, value.copyOf())?.fill(0)
    }

    override suspend fun delete(key: String) {
        entries.remove(key)?.fill(0)
    }

    override suspend fun keys(): Set<String> = entries.keys.toSet()
}

var Feature.deviceVault by CreateSlot<DeviceVault>()
