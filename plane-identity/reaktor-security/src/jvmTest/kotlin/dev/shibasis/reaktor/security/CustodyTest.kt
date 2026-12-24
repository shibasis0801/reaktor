package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.auth.CredentialStore
import dev.shibasis.reaktor.secrets.DesktopKeychainVault
import dev.shibasis.reaktor.secrets.KeyHandle
import dev.shibasis.reaktor.secrets.KeyProtection
import dev.shibasis.reaktor.secrets.KeyProtectionPolicy
import dev.shibasis.reaktor.secrets.Secret
import dev.shibasis.reaktor.secrets.SecretAccessTier
import dev.shibasis.reaktor.secrets.SecretRef
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CustodyTest {
    private class Records : CredentialStore {
        val entries = mutableMapOf<String, ByteArray>()
        override fun read(key: String): ByteArray? = entries[key]?.copyOf()

        override fun write(key: String, value: ByteArray) {
            entries[key] = value.copyOf()
        }

        override fun create(key: String, value: ByteArray): Boolean {
            if (key in entries) return false
            write(key, value)
            return true
        }

        override fun delete(key: String) {
            entries.remove(key)
        }
    }

    private val ref = SecretRef.keychain("app", "root", "1")
    private val type = SecretRecordType.RecoveryMetadata
    private val aad = byteArrayOf(45)
    private val clear = byteArrayOf(4, 2)

    private fun box(ref: SecretRef, records: Records) = VersionedSecretBox(
        KeyHandle(ref, SecretAccessTier.AfterFirstUnlock),
        DesktopPlatformSecretBox(ref.uri, records),
    )

    @Test
    fun rotationIsVerifiedAndOldRootCanRecoverUntilRetirement() = runTest {
        val records = Records()
        val source = box(ref, records)
        val next = ref.version("2")
        val target = box(next, records)
        val sealed = source.seal(type, "record", clear, aad)
        assertFails { source.rotateTo(target, type, "record", sealed, byteArrayOf()) }
        assertFails { source.rotateTo(box(next.copy(projectId = "other"), records), type, "record", sealed, aad) }
        assertEquals(1, records.entries.size)
        val rotated = source.rotateTo(target, type, "record", sealed, aad)
        assertEquals(2, records.entries.size)
        assertEquals(next.uri, rotated.keyAlias)
        assertFalse(next.uri in rotated.toString())
        assertFails { target.rotateTo(source, type, "record", rotated, aad) }
        assertFails { source.open(type, "record", rotated, aad) }
        assertContentEquals(clear, source.open(type, "record", sealed, aad))
        source.deleteRoot()
        assertFails { source.open(type, "record", sealed, aad) }
        assertContentEquals(clear, box(next, records).open(type, "record", rotated, aad))
    }

    @Test
    fun genericPasswordsRejectHardwareAndPresenceClaimsBeforeWrite() = runTest {
        val records = Records()
        val vault = DesktopKeychainVault("app", MacOsKeychainBackend("app", records))
        for (protection in listOf(KeyProtection.AppBound, KeyProtection.StrongBiometry, KeyProtection.UserPresence)) {
            val handle = KeyProtectionPolicy(protection).toHandle(ref)
            assertFailsWith<IllegalArgumentException> { vault.writeSecret(handle, Secret(clear)) }
            assertFailsWith<IllegalArgumentException> { PlatformSecurity.secretBox(handle) }
        }
        assertTrue(records.entries.isEmpty())
        vault.write(ref.uri, clear)
        val reader = DesktopKeychainVault("app", MacOsKeychainBackend("app", records))
        assertContentEquals(clear, reader.read(ref.uri))
        assertEquals(SecretAccessTier.AfterFirstUnlock, reader.handleOf(ref.uri)?.tier)
        assertFails { PlatformSecurity.secretBox(KeyHandle(ref.version("latest"), SecretAccessTier.AfterFirstUnlock)) }
    }
}
