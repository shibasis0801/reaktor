package dev.shibasis.reaktor.secrets

import dev.shibasis.reaktor.core.framework.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Syncs encrypted AES-256-GCM credential envelopes with a private git repository file while keeping
 * the 256-bit master key strictly inside an OS [DeviceVault] (macOS Keychain / Android Keystore / iOS Keychain).
 */
class EncryptedGitVault(
    private val vaultFile: Path,
    private val deviceVault: DeviceVault,
    private val masterKeyName: String = MASTER_KEY_NAME,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val random = SecureRandom()

    suspend fun put(record: CredentialRecord) {
        val key = ensureMasterKey()
        val plaintext = json.encodeToString(CredentialRecord.serializer(), record).encodeToByteArray()
        try {
            val sealed = seal(key, record.id, plaintext, clock())
            val current = readEnvelope()
            writeEnvelope(current.copy(entries = current.entries + (record.id to sealed)))
            deviceVault.write(localKey(record.id), plaintext)
        } finally {
            plaintext.fill(0)
            key.fill(0)
        }
    }

    suspend fun get(id: String): CredentialRecord? {
        val entry = readEnvelope().entries[id] ?: return null
        val key = deviceVault.read(masterKeyName) ?: error("Master vault key missing")
        return try {
            val plaintext = open(key, id, entry)
            try {
                deviceVault.write(localKey(id), plaintext)
                json.decodeFromString(CredentialRecord.serializer(), plaintext.decodeToString())
            } finally {
                plaintext.fill(0)
            }
        } finally {
            key.fill(0)
        }
    }

    suspend fun listIds(): Set<String> = readEnvelope().entries.keys

    suspend fun delete(id: String) {
        deviceVault.delete(localKey(id))
        val current = readEnvelope()
        if (id in current.entries) writeEnvelope(current.copy(entries = current.entries - id))
    }

    suspend fun syncFromGitToDevice(): Int {
        val envelope = readEnvelope()
        val key = deviceVault.read(masterKeyName) ?: return 0
        try {
            envelope.entries.forEach { (id, entry) ->
                val plaintext = open(key, id, entry)
                try {
                    deviceVault.write(localKey(id), plaintext)
                } finally {
                    plaintext.fill(0)
                }
            }
            return envelope.entries.size
        } finally {
            key.fill(0)
        }
    }

    suspend fun exportMasterKeyBase64(): String {
        val key = ensureMasterKey()
        return try {
            Base64.getEncoder().encodeToString(key)
        } finally {
            key.fill(0)
        }
    }

    /** Authenticate every entry before replacing the device key, including after an interrupted import. */
    suspend fun importMasterKeyBase64(encodedKey: String) {
        val raw = Base64.getDecoder().decode(encodedKey.trim())
        try {
            require(raw.size == AES_KEY_BYTES) { "Vault master key must be 32 bytes (256-bit AES)." }
            readEnvelope().entries.forEach { (id, entry) -> open(raw, id, entry).fill(0) }
            deviceVault.write(masterKeyName, raw)
        } finally {
            raw.fill(0)
        }
    }

    private suspend fun ensureMasterKey(): ByteArray {
        deviceVault.read(masterKeyName)?.let { existing ->
            check(existing.size == AES_KEY_BYTES) { "Invalid vault key. Recovery required." }
            return existing
        }
        check(readEnvelope().entries.isEmpty()) { "Existing vault requires key recovery" }
        val generated = ByteArray(AES_KEY_BYTES).also(random::nextBytes)
        deviceVault.write(masterKeyName, generated)
        return generated
    }

    private fun seal(key: ByteArray, entryId: String, plaintext: ByteArray, nowMillis: Long): SealedVaultEntry {
        val iv = ByteArray(GCM_IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, ALGORITHM), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("reaktor.git.vault.v1:$entryId".encodeToByteArray())
        val encrypted = cipher.doFinal(plaintext)
        return SealedVaultEntry(
            ivBase64 = Base64.getEncoder().encodeToString(iv),
            ciphertextBase64 = Base64.getEncoder().encodeToString(encrypted),
            updatedAtMillis = nowMillis,
        )
    }

    private fun open(key: ByteArray, entryId: String, entry: SealedVaultEntry): ByteArray {
        val iv = Base64.getDecoder().decode(entry.ivBase64)
        val ciphertext = Base64.getDecoder().decode(entry.ciphertextBase64)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, ALGORITHM), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("reaktor.git.vault.v1:$entryId".encodeToByteArray())
        return cipher.doFinal(ciphertext)
    }

    private suspend fun readEnvelope(): EncryptedVaultEnvelope = withContext(Dispatchers.IO) {
        if (!Files.exists(vaultFile)) return@withContext EncryptedVaultEnvelope()
        val text = Files.readString(vaultFile)
        check(text.isNotBlank()) { "Empty vault file. Recovery required." }
        json.decodeFromString(EncryptedVaultEnvelope.serializer(), text).also {
            check(it.version == EncryptedVaultEnvelope.FORMAT_VERSION) { "Unsupported vault format" }
        }
    }

    private suspend fun writeEnvelope(envelope: EncryptedVaultEnvelope) = withContext(Dispatchers.IO) {
        vaultFile.parent?.let { Files.createDirectories(it) }
        val encoded = json.encodeToString(EncryptedVaultEnvelope.serializer(), envelope)
        val temp = Files.createTempFile(vaultFile.parent, "vault-", ".tmp")
        Files.writeString(temp, encoded)
        Files.move(temp, vaultFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun localKey(id: String): String = "cred:$id"

    private companion object {
        const val MASTER_KEY_NAME = "reaktor.vault.master.v1"
        const val ALGORITHM = "AES"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AES_KEY_BYTES = 32
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
