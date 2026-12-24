package dev.shibasis.reaktor.crypto

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignatureAndMacVectorsTest {

    @Test
    fun sha512MatchesFips180Vectors() = runTest {
        assertEquals(
            "cf83e1357eefb8bdf1542850d66d8007d620e4050b5715dc83f4a921d36ce9ce" +
                "47d0d13c5d85f2b0ff8318d2877eec2f63b931bd47417a81a538327af927da3e",
            crypto().sha512Hex(ByteArray(0)),
        )
        assertEquals(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a" +
                "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            crypto().sha512Hex("abc"),
        )
    }

    @Test
    fun hmacMatchesRfc4231VectorsAndConstantTimeVerify() = runTest {
        val key1 = ByteArray(20) { 0x0b }
        val data1 = "Hi There".encodeToByteArray()
        val expected256Tc1 = "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"
        val expected512Tc1 = "87aa7cdea5ef619d4ff0b4241a1d6cb02379f4e2ce4ec2787ad0b30545e17cde" +
            "daa833b7d6b8a702038b274eaea3f4e4be9d914eeb61f1702e696c203a126854"

        val mac256 = crypto().hmacSha256(key1, data1)
        val mac512 = crypto().hmacSha512(key1, data1)
        assertEquals(expected256Tc1, mac256.toHex())
        assertEquals(expected512Tc1, mac512.toHex())
        assertTrue(crypto().verifyHmacSha256(key1, data1, mac256))
        assertTrue(crypto().verifyHmacSha512(key1, data1, mac512))

        val tampered = mac256.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        assertFalse(crypto().verifyHmacSha256(key1, data1, tampered))
        assertFalse(crypto().verifyHmacSha256(key1, data1, mac256.copyOf(31)))

        val key2 = "Jefe".encodeToByteArray()
        val data2 = "what do ya want for nothing?".encodeToByteArray()
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            crypto().hmacSha256(key2, data2).toHex(),
        )
        assertEquals(
            "164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea250554" +
                "9758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737",
            crypto().hmacSha512(key2, data2).toHex(),
        )
    }

    @Test
    fun ed25519MatchesRfc8032DeterministicTestVectors() = runTest {
        val vectors = listOf(
            Ed25519Vector(
                seed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                publicKey = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
                message = "",
                signature = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                    "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            Ed25519Vector(
                seed = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                publicKey = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
                message = "72",
                signature = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            Ed25519Vector(
                seed = "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
                publicKey = "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
                message = "af82",
                signature = "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                    "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        )

        for (vector in vectors) {
            val seed = PrivateKey(hexToBytes(vector.seed)!!)
            val pub = PublicKey(hexToBytes(vector.publicKey)!!)
            val msg = hexToBytes(vector.message)!!
            val signed = crypto().sign(SignatureAlgorithm.ED25519, seed, msg)
            assertEquals(vector.signature, signed.bytes.toHex())
            assertTrue(crypto().verify(SignatureAlgorithm.ED25519, pub, msg, signed))
        }
    }

    @Test
    fun ed25519RejectsWycheproofMalleableAndMalformedSignatures() = runTest {
        val pub = PublicKey(hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")!!)
        val validSig = hexToBytes(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )!!
        val malleableSig = addOrderLToSignatureS(validSig)

        assertFalse(crypto().verify(SignatureAlgorithm.ED25519, pub, ByteArray(0), SignatureBytes(malleableSig)))
        assertFalse(crypto().verify(SignatureAlgorithm.ED25519, pub, ByteArray(0), SignatureBytes(validSig.copyOf(63))))
        assertFalse(
            crypto().verify(SignatureAlgorithm.ED25519, pub, ByteArray(0), SignatureBytes(validSig + byteArrayOf(0))),
        )
        assertFalse(crypto().verify(SignatureAlgorithm.ED25519, pub, byteArrayOf(1), SignatureBytes(validSig)))
        val generated = crypto().generateSigningKeyPair(SignatureAlgorithm.ED25519)
        val payload = "reaktor-i0".encodeToByteArray()
        val freshSig = crypto().sign(SignatureAlgorithm.ED25519, generated.privateKey, payload)
        assertTrue(crypto().verify(SignatureAlgorithm.ED25519, generated.publicKey, payload, freshSig))
        assertFalse(crypto().verify(SignatureAlgorithm.ED25519, pub, payload, freshSig))
    }

    @Test
    fun es256MatchesRfc7515VectorAndRejectsWycheproofEdgeCases() = runTest {
        val uncompressedPublicKey = hexToBytes(
            "04" +
                "7fcdce2770f6c45d4183cbee6fdb4b7b580733357be9ef13bacf6e3c7bd15445" +
                "c7f144cd1bbd9b7e872cdfedb9eeb9f4b3695d6ea90b24ad8a4623288588e5ad",
        )!!
        val rfcPrivateScalar = hexToBytes("8e9b109e719098bf980487df1f5d77e9cb29606ebed2263b5f57c213df84f4b2")!!
        val signingInput = (
            "eyJhbGciOiJFUzI1NiJ9." +
                "eyJpc3MiOiJqb2UiLA0KICJleHAiOjEzMDA4MTkzODAsDQogImh0dHA6Ly9leGFtcGxlLmNvbS9pc19yb290Ijp0cnVlfQ"
            ).encodeToByteArray()
        val rfcSignature = hexToBytes(
            "0ed1215379636c483c2f7f155807d402a3b228033af97c7e17819ac3169ea665" +
                "c50a07d38c3c70e5d8f12daf084a5480a66590c5f293509a8f3f7f8a83a354d5",
        )!!
        val rfcPublicKey = PublicKey(uncompressedPublicKey)
        assertTrue(crypto().verify(SignatureAlgorithm.ES256, rfcPublicKey, signingInput, SignatureBytes(rfcSignature)))
        val tampered = "tampered".encodeToByteArray()
        assertFalse(crypto().verify(SignatureAlgorithm.ES256, rfcPublicKey, tampered, SignatureBytes(rfcSignature)))
        val reSigned = crypto().sign(SignatureAlgorithm.ES256, PrivateKey(rfcPrivateScalar), signingInput)
        assertTrue(crypto().verify(SignatureAlgorithm.ES256, rfcPublicKey, signingInput, reSigned))

        val generated = crypto().generateSigningKeyPair(SignatureAlgorithm.ES256)
        val signed = crypto().sign(SignatureAlgorithm.ES256, generated.privateKey, signingInput)
        assertEquals(ES256_SIGNATURE_BYTES, signed.bytes.size)
        assertTrue(crypto().verify(SignatureAlgorithm.ES256, generated.publicKey, signingInput, signed))
        assertFalse(crypto().verify(SignatureAlgorithm.ES256, rfcPublicKey, signingInput, signed))

        val zeroR = ByteArray(64).also { it[63] = 1 }
        val zeroS = ByteArray(64).also { it[31] = 1 }
        val overflowOrder = hexToBytes(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551" +
                "0000000000000000000000000000000000000000000000000000000000000001",
        )!!
        assertFalse(crypto().verify(SignatureAlgorithm.ES256, generated.publicKey, signingInput, SignatureBytes(zeroR)))
        assertFalse(crypto().verify(SignatureAlgorithm.ES256, generated.publicKey, signingInput, SignatureBytes(zeroS)))
        assertFalse(
            crypto().verify(SignatureAlgorithm.ES256, generated.publicKey, signingInput, SignatureBytes(overflowOrder)),
        )
        assertFalse(
            crypto().verify(
                SignatureAlgorithm.ES256,
                generated.publicKey,
                signingInput,
                SignatureBytes(signed.bytes.copyOf(63)),
            ),
        )
    }

    @Test
    fun aesGcmAndCsprngRejectMalformedParameters() = runTest {
        assertFailsWith<IllegalArgumentException> { crypto().randomBytes(-1) }
        assertEquals(0, crypto().randomBytes(0).size)
        assertFailsWith<IllegalArgumentException> {
            crypto().seal(SecretKey(ByteArray(16)), "short-key".encodeToByteArray())
        }
        val key = SecretKey(crypto().randomBytes(SECRET_KEY_BYTES))
        assertNull(crypto().open(key, Sealed(ByteArray(8), ByteArray(32))))
        assertNull(crypto().open(key, Sealed(ByteArray(NONCE_BYTES), ByteArray(8))))
        assertTrue(constantTimeEquals("secret-token", "secret-token"))
        assertFalse(constantTimeEquals("secret-token", "secret-tokeN"))
    }

    private data class Ed25519Vector(
        val seed: String,
        val publicKey: String,
        val message: String,
        val signature: String,
    )

    private fun addOrderLToSignatureS(signature: ByteArray): ByteArray {
        val order = intArrayOf(
            0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58,
            0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14,
            0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0x10,
        )
        val out = signature.copyOf()
        var carry = 0
        for (i in 0 until 32) {
            val sum = (out[32 + i].toInt() and 0xFF) + order[i] + carry
            out[32 + i] = (sum and 0xFF).toByte()
            carry = sum ushr 8
        }
        return out
    }
}
