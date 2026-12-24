package dev.shibasis.reaktor.crypto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JVM and Android implementation backed by JCA CSPRNG, digests, HMAC, HKDF, AES-256-GCM,
 * ECDH P-256, Ed25519, and ES256.
 */
private class JcaCrypto : Crypto {
    private val random = SecureRandom()

    override suspend fun randomBytes(count: Int): ByteArray = withContext(Dispatchers.Default) {
        require(count >= 0) { "Random byte count must be non-negative" }
        if (count == 0) ByteArray(0) else ByteArray(count).also(random::nextBytes)
    }

    override suspend fun generateKeyPair(): KeyPair = withContext(Dispatchers.Default) {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        val pair = generator.generateKeyPair()
        agreementPair(pair.public.encoded, pair.private.encoded)
    }

    override suspend fun agree(privateKey: PrivateKey, peer: PublicKey): SharedSecret =
        withContext(Dispatchers.Default) {
            val factory = KeyFactory.getInstance("EC")
            val agreement = KeyAgreement.getInstance("ECDH")
            val encodedKey = SignatureAlgorithm.ES256.pkcs8(privateKey.bytes)
            val encodedPeer = SignatureAlgorithm.ES256.spki(peer.bytes)
            agreement.init(factory.generatePrivate(PKCS8EncodedKeySpec(encodedKey)))
            agreement.doPhase(factory.generatePublic(X509EncodedKeySpec(encodedPeer)), true)
            SharedSecret(agreement.generateSecret())
        }

    override suspend fun deriveKey(
        material: ByteArray,
        info: ByteArray,
        salt: ByteArray,
        length: Int,
    ): SecretKey = withContext(Dispatchers.Default) {
        SecretKey(hkdf(material, salt, info, length))
    }

    override suspend fun seal(
        key: SecretKey,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): Sealed = withContext(Dispatchers.Default) {
        require(key.bytes.size == SECRET_KEY_BYTES) { "AES-256-GCM requires a 32-byte key" }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.bytes, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
        Sealed(nonce, cipher.doFinal(plaintext))
    }

    override suspend fun open(
        key: SecretKey,
        sealed: Sealed,
        associatedData: ByteArray,
    ): ByteArray? = withContext(Dispatchers.Default) {
        if (key.bytes.size != SECRET_KEY_BYTES || sealed.nonce.size != NONCE_BYTES) return@withContext null
        if (sealed.ciphertext.size < GCM_TAG_BYTES) return@withContext null
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key.bytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, sealed.nonce),
            )
            if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            cipher.doFinal(sealed.ciphertext)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    override suspend fun sha256(bytes: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        JvmDigests.sha256(bytes)
    }

    override suspend fun sha512(bytes: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        JvmDigests.sha512(bytes)
    }

    override suspend fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        computeHmac("HmacSHA256", key, data)
    }

    override suspend fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        computeHmac("HmacSHA512", key, data)
    }

    override suspend fun generateSigningKeyPair(algorithm: SignatureAlgorithm): SigningKeyPair =
        withContext(Dispatchers.Default) { JcaSigning.generateKeyPair(algorithm, random) }

    override suspend fun sign(
        algorithm: SignatureAlgorithm,
        privateKey: PrivateKey,
        message: ByteArray,
    ): SignatureBytes = withContext(Dispatchers.Default) {
        JcaSigning.sign(algorithm, privateKey, message, random)
    }

    override suspend fun verify(
        algorithm: SignatureAlgorithm,
        publicKey: PublicKey,
        message: ByteArray,
        signature: SignatureBytes,
    ): Boolean = withContext(Dispatchers.Default) {
        JcaSigning.verify(algorithm, publicKey, message, signature)
    }

    private fun computeHmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray {
        val effectiveKey = if (key.isEmpty()) ByteArray(1) else key
        val mac = Mac.getInstance(algorithm)
        mac.init(SecretKeySpec(effectiveKey, algorithm))
        return mac.doFinal(data)
    }

    private fun hkdf(material: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val hashLength = mac.macLength
        require(length in 1..(255 * hashLength)) { "HKDF length out of range: $length" }

        val effectiveSalt = if (salt.isEmpty()) ByteArray(hashLength) else salt
        mac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
        val pseudoRandomKey = mac.doFinal(material)

        mac.init(SecretKeySpec(pseudoRandomKey, "HmacSHA256"))
        return expandHkdf(mac, info, length)
    }

    private fun expandHkdf(mac: Mac, info: ByteArray, length: Int): ByteArray {
        val output = ByteArray(length)
        var block = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            val take = minOf(block.size, length - written)
            block.copyInto(output, written, 0, take)
            written += take
            counter++
        }
        return output
    }

    private companion object {
        const val GCM_TAG_BITS = 128
    }
}

private val instance: Crypto by lazy { JcaCrypto() }

actual fun crypto(): Crypto = instance
