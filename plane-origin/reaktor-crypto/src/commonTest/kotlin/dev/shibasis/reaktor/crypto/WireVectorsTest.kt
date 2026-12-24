package dev.shibasis.reaktor.crypto

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WireVectorsTest {
    @Test
    fun p256AgreementMatchesRfc5903SectionEightWithRawAndDerKeys() = runTest {
        val scalar = "c88f01f510d9ac3f70a292daa2316de544e9aab8afe84049c62a9c57862d1433".hexToByteArray()
        val point = (
            "04d12dfb5289c8d4f81208b70270398c342296970a0bccb74c736fc7554494bf63" +
                "56fbf3ca366cc23e8157854c13c58d6aac23f046ada30f8353e74f33039872ab"
            ).hexToByteArray()
        val expected = "d6840f6b42f6edafd13116e0e12565202fef8e9ece7dce03812464d04b9442de"
        val privateDer = "3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420".hexToByteArray()
        val publicDer = "3059301306072a8648ce3d020106082a8648ce3d030107034200".hexToByteArray()
        assertEquals(expected, crypto().agree(PrivateKey(scalar), PublicKey(point)).bytes.toHex())
        val secret = crypto().agree(PrivateKey(privateDer + scalar), PublicKey(publicDer + point))
        assertEquals(expected, secret.bytes.toHex())
    }

    @Test
    fun existingWebPrivateKeysRetainTheirSecretWhenReencoded() = runTest {
        val pair = crypto().generateKeyPair()
        assertEquals(91, pair.publicKey.bytes.size)
        assertEquals(67, pair.privateKey.bytes.size)
        val prefix = "308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420".hexToByteArray()
        val scalar = pair.privateKey.bytes.copyOfRange(35, 67)
        val point = pair.publicKey.bytes.copyOfRange(26, 91)
        val legacy = prefix + scalar + "a144034200".hexToByteArray() + point
        assertContentEquals(pair.privateKey.bytes, SignatureAlgorithm.ES256.pkcs8(legacy))
        val peer = crypto().generateKeyPair()
        val expected = crypto().agree(peer.privateKey, pair.publicKey)
        assertContentEquals(expected.bytes, crypto().agree(PrivateKey(legacy), peer.publicKey).bytes)
    }

    @Test
    fun aes256GcmOpensKnownZeroKeyVectorsAndRejectsTruncatedTags() = runTest {
        val key = SecretKey(ByteArray(32))
        val empty = ByteArray(12) + "530f8afbc74536b9a963b4f1c4cb738b".hexToByteArray()
        val sealed = assertNotNull(Sealed.fromBytes(empty))
        assertContentEquals(ByteArray(0), crypto().open(key, sealed))
        assertNull(Sealed.fromBytes(empty.copyOf(empty.size - 1)))
        val ciphertext = "cea7403d4d606b6e074ec5d3baf39d18d0d1c8a799996bf0265b98b5d48ab919".hexToByteArray()
        val block = Sealed(ByteArray(12), ciphertext)
        assertContentEquals(ByteArray(16), crypto().open(key, block))
        assertNull(crypto().open(key, block, byteArrayOf(1)))
    }

    @Test
    fun allSignersProduceCanonicalKeysAndSignatures() = runTest {
        val message = "π\u0000日本".encodeToByteArray()
        for (algorithm in SignatureAlgorithm.entries) {
            val pair = crypto().generateSigningKeyPair(algorithm)
            val ed = algorithm == SignatureAlgorithm.ED25519
            assertEquals(if (ed) 44 else 91, pair.publicKey.bytes.size)
            assertEquals(if (ed) 48 else 67, pair.privateKey.bytes.size)
            val signature = crypto().sign(algorithm, pair.privateKey, message)
            assertContentEquals(signature.bytes, algorithm.canonicalSignature(signature.bytes).bytes)
            assertTrue(crypto().verify(algorithm, pair.publicKey, message, signature))
            val malformed = PublicKey(pair.publicKey.bytes + byteArrayOf(0))
            assertFalse(crypto().verify(algorithm, malformed, message, signature))
        }
    }

    @Test
    fun rfc7515HighSNormalizesToItsLowSTwinWithoutChangingR() {
        val r = "0ed1215379636c483c2f7f155807d402a3b228033af97c7e17819ac3169ea665"
        val high = "c50a07d38c3c70e5d8f12daf084a5480a66590c5f293509a8f3f7f8a83a354d5"
        val low = "3af5f82b73c38f1b270ed250f7b5ab7f168169e7b4844dea647a4b3878bfd07c"
        val input = (r + high).hexToByteArray()
        val result = SignatureAlgorithm.ES256.canonicalSignature(input)
        assertEquals(r + low, result.bytes.toHex())
        assertEquals(r + high, input.toHex())
    }

    @Test
    fun rejectsInvalidScalarsKeyAlgorithmsAndHkdfBounds() = runTest {
        val order = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551".hexToByteArray()
        val peer = crypto().generateKeyPair().publicKey
        for (scalar in listOf(ByteArray(32), order)) {
            assertFailsWith<IllegalArgumentException> { crypto().agree(PrivateKey(scalar), peer) }
        }
        val ed = crypto().generateSigningKeyPair(SignatureAlgorithm.ED25519)
        assertFailsWith<IllegalArgumentException> { crypto().agree(ed.privateKey, peer) }
        for (size in listOf(0, 255 * SHA256_BYTES + 1)) {
            assertFailsWith<IllegalArgumentException> { crypto().deriveKey(byteArrayOf(1), "", length = size) }
        }
    }
}
