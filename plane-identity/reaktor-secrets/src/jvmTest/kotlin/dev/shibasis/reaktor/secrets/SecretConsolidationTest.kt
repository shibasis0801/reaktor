package dev.shibasis.reaktor.secrets

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecretConsolidationTest {
    @Test
    fun secretWrapperRedactsToStringSupportsConstantTimeEqualityAndWipe() {
        val raw = "sk-live-do-not-log-12345"
        val wrapped = Secret(raw)
        assertEquals(Secret.REDACTED, wrapped.toString())
        assertFalse(raw in wrapped.toString())
        assertEquals(raw, wrapped.reveal { it })
        assertEquals(Secret(raw), wrapped)
        assertNotEquals(Secret("other"), wrapped)

        val mapped = wrapped.map { it.length }
        assertEquals(Secret.REDACTED, mapped.toString())
        assertEquals(raw.length, mapped.unsafeReveal())

        val bytes = Secret(byteArrayOf(1, 2, 3, 4))
        assertEquals(Secret.REDACTED, bytes.toString())
        bytes.wipe()
        assertContentEquals(byteArrayOf(0, 0, 0, 0), bytes.unsafeReveal())

        val secretValue = SecretValue(SecretRef.keychain("svc", "tok"), raw)
        assertFalse(raw in secretValue.toString())
        val record = CredentialRecord("id-1", "API", "alice", raw)
        assertFalse(raw in record.toString())
    }

    @Test
    fun secretRefSupportsProviderNeutralUrisAndLegacyGcpPaths() {
        val gcp = SecretRef.gcp("proj-1", "db-pass", "3")
        assertEquals("projects/proj-1/secrets/db-pass/versions/3", gcp.resourceName)
        assertEquals("gcp://proj-1/db-pass@3", gcp.uri)
        assertEquals(gcp, SecretRef.parse(gcp.resourceName))
        assertEquals(gcp, SecretRef.parse(gcp.uri))

        val keychain = SecretRef.keychain("dev.reaktor.desktop", "session-key")
        assertEquals(SecretProvider.Keychain, keychain.provider)
        assertEquals("keychain://dev.reaktor.desktop/session-key@latest", keychain.uri)
        assertEquals(keychain, SecretRef.parse(keychain.uri))

        val keystore = SecretRef.keystore("android-app", "device-signing-key", "2")
        assertEquals(keystore, SecretRef.parse(keystore.uri))

        val vault = SecretRef.vault("team-vault", "signing-cert")
        assertEquals(vault, SecretRef.parse(vault.uri))

        assertFailsWith<IllegalArgumentException> { SecretRef.parse("unknown://ns/key") }
    }

    @Test
    fun desktopKeychainVaultEnforcesAccessTierHandlesAndPresenceGate() = runTest {
        val backend = MemoryKeychainBackend()
        val vault = DesktopKeychainVault("dev.reaktor.test", backend)

        val backgroundHandle = KeyHandle(
            ref = SecretRef.keychain("dev.reaktor.test", "sync-token"),
            tier = SecretAccessTier.AfterFirstUnlock,
        )
        val strongHandle = KeyHandle(
            ref = SecretRef.keychain("dev.reaktor.test", "prod-signing-key"),
            tier = SecretAccessTier.StrongBiometry,
            hardwareBacked = true,
        )
        assertFailsWith<IllegalArgumentException> {
            KeyHandle(
                ref = SecretRef.keychain("dev.reaktor.test", "bad"),
                tier = SecretAccessTier.StrongBiometry,
                exportable = true,
            )
        }

        vault.writeSecret(backgroundHandle, Secret("sync-bytes".encodeToByteArray()))
        vault.writeSecret(strongHandle, Secret("p256-private".encodeToByteArray()))
        assertEquals(SecretAccessTier.StrongBiometry, backend.tierOf("dev.reaktor.test", strongHandle.vaultKey))

        val backgroundRead = vault.readSecretWithDefaultGate(backgroundHandle).getOrThrow()
        assertEquals("sync-bytes", backgroundRead.reveal { it.decodeToString() })

        val deniedStrong = vault.readSecretWithDefaultGate(strongHandle)
        assertTrue(deniedStrong.isFailure)
        assertTrue(deniedStrong.exceptionOrNull() is SecurityException)

        val approvedStrong = vault.readSecret(strongHandle) { tier, _ ->
            tier == SecretAccessTier.StrongBiometry
        }.getOrThrow()
        assertEquals("p256-private", approvedStrong.reveal { it.decodeToString() })
        assertEquals(strongHandle, vault.handleOf(strongHandle.vaultKey))
    }

    @Test
    fun storedProtectionSurvivesReopenAndRejectsDowngradesAndRawAccess() = runTest {
        val backend = MemoryKeychainBackend()
        val ref = SecretRef.keychain("service", "signing", "1")
        val handle = KeyProtectionPolicy(KeyProtection.StrongBiometry).toHandle(ref)
        val payload = byteArrayOf(1, 2, 3)
        DesktopKeychainVault("service", backend).writeSecret(handle, Secret(payload))
        val reopened = DesktopKeychainVault("service", backend)
        assertEquals(handle, reopened.handleOf(ref.uri))
        val downgrade = KeyHandle(ref, SecretAccessTier.AfterFirstUnlock)
        assertTrue(reopened.readSecret(downgrade) { _, _ -> true }.isFailure)
        assertFailsWith<IllegalStateException> { reopened.read(ref.uri) }
        assertFailsWith<IllegalStateException> { reopened.write(ref.uri, byteArrayOf(0)) }
        assertFailsWith<IllegalStateException> { reopened.delete(ref.uri) }
        assertFailsWith<IllegalArgumentException> { DesktopKeychainVault("other", backend).read(ref.uri) }
        assertTrue(reopened.readSecret(handle.copy(hardwareBacked = false)) { _, _ -> true }.isFailure)
        val result = reopened.readSecret(handle) { _, _ -> true }.getOrThrow()
        assertContentEquals(payload, result.unsafeReveal())
    }

    @Test
    fun backgroundKeysRoundTripByNameAndCanonicalUri() = runTest {
        val vault = DesktopKeychainVault("service", MemoryKeychainBackend())
        val uri = SecretRef.keychain("service", "background").uri
        vault.write("background", byteArrayOf(7))
        assertContentEquals(byteArrayOf(7), vault.read(uri))
        assertContentEquals(byteArrayOf(7), vault.read("background"))
        assertEquals(setOf(uri), vault.keys())
        vault.delete(uri)
        assertEquals(null, vault.read("background"))
    }

    @Test
    fun appBoundKeysCannotBeImportedOrReadAsCredentials() = runTest {
        val vault = DesktopKeychainVault("service", MemoryKeychainBackend())
        val ref = SecretRef.keychain("service", "receipt")
        val handle = KeyProtectionPolicy(KeyProtection.AppBound).toHandle(ref)
        assertFailsWith<IllegalArgumentException> { vault.writeSecret(handle, Secret(byteArrayOf(7))) }
        assertTrue(vault.readSecret(handle) { _, _ -> true }.isFailure)
    }

    @Test
    fun malformedReferencesAndCredentialMetadataDoNotLeakThroughDiagnostics() {
        val sensitive = "sensitive-record"
        val ref = SecretRef.keychain("service", "account")
        listOf("/suffix", "@2", "\u0000", "\n", "%2f", "?query", "#fragment").forEach { suffix ->
            val failure = assertFailsWith<IllegalArgumentException> { ref.copy(secretId = sensitive + suffix) }
            assertFalse(sensitive in failure.message.orEmpty())
        }
        val record = CredentialRecord(sensitive, sensitive, sensitive, sensitive, sensitive, sensitive)
        assertFalse(sensitive in record.toString())
        assertFalse(sensitive in SecretValue(ref, sensitive, sensitive, sensitive).toString())
    }

    @Test
    fun gcpRejectsLocalHandlesBeforeRequestingCredentials() = runTest {
        val store = JvmGcpSecretManagerStore()
        val ref = SecretRef.keychain("service", "account")
        assertTrue(store.get(ref).exceptionOrNull() is IllegalArgumentException)
        assertTrue(store.addVersion(ref, "value").exceptionOrNull() is IllegalArgumentException)
    }
}
