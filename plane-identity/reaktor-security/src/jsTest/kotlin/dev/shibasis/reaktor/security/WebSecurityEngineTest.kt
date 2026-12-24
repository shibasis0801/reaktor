package dev.shibasis.reaktor.security

import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebSecurityEngineTest {
    @Test
    fun webPlatformSecretBoxSealsOpensBindsAadAndDeletesRoot() = runTest {
        val box = WebPlatformSecretBox("test.web.secretbox.v1")
        try {
            val plaintext = "web e2ee root secret payload".encodeToByteArray()
            val aad = "tenant/app/user".encodeToByteArray()
            val sealed = box.seal(SecretRecordType.MlsDeviceIdentity, "rec-1", plaintext, aad)
            assertEquals(1, sealed.version)
            assertEquals("AES-256-GCM", sealed.algorithm)
            assertEquals(12, sealed.nonce.size)
            assertFalse(sealed.ciphertext.contentEquals(plaintext))

            val opened = box.open(SecretRecordType.MlsDeviceIdentity, "rec-1", sealed, aad)
            assertContentEquals(plaintext, opened)

            // Wrong AAD must fail authentication
            assertFailsWith<Throwable> {
                box.open(SecretRecordType.MlsDeviceIdentity, "rec-1", sealed, "wrong-aad".encodeToByteArray())
            }
            // Wrong record type must fail authentication
            assertFailsWith<Throwable> {
                box.open(SecretRecordType.AttachmentCache, "rec-1", sealed, aad)
            }
            // Tampered ciphertext must fail authentication
            val tampered = sealed.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
            assertFailsWith<Throwable> {
                box.open(SecretRecordType.MlsDeviceIdentity, "rec-1", sealed.copy(ciphertext = tampered), aad)
            }
            // Deleting root renders previously sealed records unreadable with missing-root message
            WebPlatformSecretBox(sealed.keyAlias).deleteRoot()
            val missing = assertFailsWith<IllegalStateException> {
                box.open(SecretRecordType.MlsDeviceIdentity, "rec-1", sealed, aad)
            }
            assertTrue(missing.message?.contains("root key is unavailable", ignoreCase = true) == true)
        } finally {
            box.deleteRoot()
        }
    }

    @Test
    fun wasmSecurityEngineRoundTripsEngineLifecycleStorageAndAttachments() = runTest {
        val loaded = loadWasmFromBuild()
        assertTrue(loaded, "Expected built rsec_web.mjs + rsec_web.wasm artifacts to load in jsNodeTest")
        assertTrue(PlatformSecurity.available)

        val storageKey = SecurityEngineFactory.storageKey()
        assertEquals(32, storageKey.size)
        val aad = "storage-aad".encodeToByteArray()
        val secret = "mls-snapshot-bytes".encodeToByteArray()
        val encrypted = SecurityEngineFactory.sealStorage(storageKey, aad, secret)
        assertContentEquals(secret, SecurityEngineFactory.openStorage(storageKey, aad, encrypted))

        val attachmentPlain = ByteArray(100_000) { (it % 251).toByte() }
        val sealedAttachment = SecurityEngineFactory.sealAttachment(attachmentPlain)
        assertEquals(32, sealedAttachment.key.size)
        assertEquals(32, sealedAttachment.digest.size)
        val openedAttachment = SecurityEngineFactory.openAttachment(
            sealedAttachment.key,
            sealedAttachment.digest,
            sealedAttachment.ciphertext,
        )
        assertContentEquals(attachmentPlain, openedAttachment)

        // Verify full WASM MLS engine creation, device proof, snapshot, and restore
        val testAuthKey = ByteArray(65).also { it[0] = 0x04; it[64] = 0x01 }
        val policy = EnginePolicy("tenant-wasm", "app-wasm", mapOf("kid-1" to testAuthKey))
        val engine = SecurityEngineFactory.create(policy, MlsCipherSuiteId.MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519)
        val pubKey: ByteArray
        val snapshot: ByteArray
        try {
            pubKey = engine.publicKey()
            assertEquals(32, pubKey.size)
            val proof = engine.proveDevice("user-1", "device-wasm-1")
            assertEquals(64, proof.size)
            snapshot = engine.snapshot()
            assertTrue(snapshot.isNotEmpty())
        } finally {
            engine.close()
        }
        val restored = SecurityEngineFactory.restore(snapshot, policy)
        try {
            assertContentEquals(pubKey, restored.publicKey())
        } finally {
            restored.close()
        }
    }

    private suspend fun loadWasmFromBuild(): Boolean {
        if (WebSecurityRuntime.ready) return true
        val promise: Promise<dynamic> = js(
            """
            Promise.all([import('node:fs'), import('node:path'), import('node:url')]).then(function (mods) {
              var fs = mods[0];
              var path = mods[1];
              var pathToFileURL = mods[2].pathToFileURL;
              var candidates = [
                path.resolve(process.cwd(), 'src/jsMain/resources/security/rsec_web.mjs'),
                path.resolve(process.cwd(), 'build/wasm/rsec_web.mjs'),
                path.resolve(process.cwd(), '../../../../plane-identity/reaktor-security/src/jsMain/resources/security/rsec_web.mjs'),
                path.resolve(process.cwd(), '../../../plane-identity/reaktor-security/src/jsMain/resources/security/rsec_web.mjs'),
                path.resolve(process.cwd(), '../../../../../reaktor/plane-identity/reaktor-security/src/jsMain/resources/security/rsec_web.mjs')
              ];
              var glue = null;
              for (var i = 0; i < candidates.length; i++) {
                var p = candidates[i];
                if (fs.existsSync(p) && fs.existsSync(p.replace(/\.mjs$/, '.wasm'))) {
                  glue = p;
                  break;
                }
              }
              if (!glue) return null;
              var wasmBytes = fs.readFileSync(glue.replace(/\.mjs$/, '.wasm'));
              var wasmModule = new WebAssembly.Module(wasmBytes);
              return import(pathToFileURL(glue).href).then(function (mod) {
                var createRsec = mod.default;
                return createRsec({
                  instantiateWasm: function (info, receive) {
                    WebAssembly.instantiate(wasmModule, info).then(receive);
                    return {};
                  }
                });
              });
            })
            """,
        ).unsafeCast<Promise<dynamic>>()
        val instance = promise.await()
        if (instance == null || instance == false) return false
        WebSecurityRuntime.install(instance)
        return true
    }
}
