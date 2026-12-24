package dev.shibasis.reaktor.secrets

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EncryptedGitVaultTest {
    @Test
    fun `encrypts credentials into git vault file and syncs across device vaults`() = runTest {
        val dir = Files.createTempDirectory("reaktor-vault-test")
        val file = dir.resolve("vault.enc.json")
        val macVault = MemoryDeviceVault("macOS Keychain")
        val writer = EncryptedGitVault(file, macVault, clock = { 100_000L })

        val record = CredentialRecord(
            id = "portal-gst",
            label = "GST Portal",
            username = "gst_user_01",
            password = "super-secret-password-99",
            url = "https://services.gst.gov.in",
        )
        writer.put(record)

        val onDisk = Files.readString(file)
        assertFalse(onDisk.contains("super-secret-password-99"))
        assertFalse(onDisk.contains("gst_user_01"))

        val secondDevice = MemoryDeviceVault("Android Keystore")
        val reader = EncryptedGitVault(file, secondDevice)
        reader.importMasterKeyBase64(writer.exportMasterKeyBase64())
        assertEquals(1, reader.syncFromGitToDevice())

        val loaded = reader.get("portal-gst")
        assertNotNull(loaded)
        assertEquals(record, loaded)

        reader.delete("portal-gst")
        assertNull(reader.get("portal-gst"))
    }

    @Test
    fun missingAndIncorrectKeysCannotReplaceAnExistingVault() = runTest {
        val directory = Files.createTempDirectory("vault-recovery")
        try {
            val file = directory.resolve("records")
            val original = EncryptedGitVault(file, MemoryDeviceVault())
            val record = CredentialRecord("key", "label", "user", "value")
            original.put(record)
            val snapshot = Files.readString(file)
            val replacement = EncryptedGitVault(file, MemoryDeviceVault())
            assertFailsWith<IllegalStateException> { replacement.put(record.copy(id = "other")) }
            assertFailsWith<IllegalStateException> { replacement.exportMasterKeyBase64() }
            assertEquals(snapshot, Files.readString(file))
            replacement.importMasterKeyBase64(original.exportMasterKeyBase64())
            val wrongKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32))
            assertFails { replacement.importMasterKeyBase64(wrongKey) }
            assertEquals(record, replacement.get(record.id))
        } finally {
            Files.walk(directory).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
