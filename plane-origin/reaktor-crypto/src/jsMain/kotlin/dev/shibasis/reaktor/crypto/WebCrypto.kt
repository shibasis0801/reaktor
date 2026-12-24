package dev.shibasis.reaktor.crypto

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import kotlin.js.Promise

private external interface CryptoKey

private external interface SubtleCrypto {
    fun generateKey(algorithm: dynamic, extractable: Boolean, usages: Array<String>): Promise<dynamic>
    fun importKey(
        format: String,
        keyData: dynamic,
        algorithm: dynamic,
        extractable: Boolean,
        usages: Array<String>,
    ): Promise<CryptoKey>

    fun exportKey(format: String, key: CryptoKey): Promise<ArrayBuffer>
    fun deriveBits(algorithm: dynamic, baseKey: CryptoKey, length: Int): Promise<ArrayBuffer>
    fun encrypt(algorithm: dynamic, key: CryptoKey, data: dynamic): Promise<ArrayBuffer>
    fun decrypt(algorithm: dynamic, key: CryptoKey, data: dynamic): Promise<ArrayBuffer>
    fun sign(algorithm: dynamic, key: CryptoKey, data: dynamic): Promise<ArrayBuffer>
    fun verify(algorithm: dynamic, key: CryptoKey, signature: dynamic, data: dynamic): Promise<Boolean>
    fun digest(algorithm: String, data: dynamic): Promise<ArrayBuffer>
}

private external interface WebCryptoApi {
    val subtle: SubtleCrypto
    fun getRandomValues(array: Uint8Array): Uint8Array
}

private fun requireWebCrypto(): WebCryptoApi {
    val available = js(
        "typeof globalThis !== 'undefined' && !!globalThis.crypto && " +
            "!!globalThis.crypto.subtle && typeof globalThis.crypto.getRandomValues === 'function'",
    ) as Boolean
    check(available) { "WebCrypto CSPRNG and SubtleCrypto are unavailable" }
    return js("globalThis.crypto").unsafeCast<WebCryptoApi>()
}

private class BrowserWebCrypto : Crypto {
    private val web: WebCryptoApi get() = requireWebCrypto()

    override suspend fun randomBytes(count: Int): ByteArray {
        require(count >= 0) { "Random byte count must be non-negative" }
        if (count == 0) return ByteArray(0)
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val chunkSize = minOf(MAX_RANDOM_CHUNK, count - offset)
            val buffer = Uint8Array(chunkSize)
            web.getRandomValues(buffer)
            for (index in 0 until chunkSize) out[offset + index] = buffer[index]
            offset += chunkSize
        }
        return out
    }

    override suspend fun generateKeyPair(): KeyPair {
        val pair = web.subtle.generateKey(ecAlgorithm("ECDH"), true, arrayOf("deriveBits")).await()
        val publicKey = web.subtle.exportKey("spki", pair.publicKey.unsafeCast<CryptoKey>()).await()
        val privateKey = web.subtle.exportKey("pkcs8", pair.privateKey.unsafeCast<CryptoKey>()).await()
        return agreementPair(publicKey.toByteArray(), privateKey.toByteArray())
    }

    override suspend fun agree(privateKey: PrivateKey, peer: PublicKey): SharedSecret {
        val algorithm = ecAlgorithm("ECDH")
        val ownKey = web.subtle.importKey(
            "pkcs8",
            SignatureAlgorithm.ES256.pkcs8(privateKey.bytes).toUint8Array(),
            algorithm,
            false,
            arrayOf("deriveBits"),
        ).await()
        val spki = SignatureAlgorithm.ES256.spki(peer.bytes)
        val peerKey = web.subtle.importKey("spki", spki.toUint8Array(), algorithm, false, emptyArray()).await()
        val derive = js("({})")
        derive.name = "ECDH"
        derive.public = peerKey
        return SharedSecret(web.subtle.deriveBits(derive, ownKey, 256).await().toByteArray())
    }

    override suspend fun deriveKey(
        material: ByteArray,
        info: ByteArray,
        salt: ByteArray,
        length: Int,
    ): SecretKey {
        require(length in 1..(255 * SHA256_BYTES)) { "HKDF length out of range: $length" }
        val hkdfKey = web.subtle.importKey("raw", material.toUint8Array(), "HKDF", false, arrayOf("deriveBits")).await()
        val algorithm = js("({})")
        algorithm.name = "HKDF"
        algorithm.hash = "SHA-256"
        algorithm.salt = salt.toUint8Array()
        algorithm.info = info.toUint8Array()
        return SecretKey(web.subtle.deriveBits(algorithm, hkdfKey, length * 8).await().toByteArray())
    }

    override suspend fun seal(
        key: SecretKey,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): Sealed {
        require(key.bytes.size == SECRET_KEY_BYTES) { "AES-256-GCM requires a 32-byte key" }
        val nonce = randomBytes(NONCE_BYTES)
        val aesKey = importAes(key, "encrypt")
        val ciphertext = web.subtle.encrypt(gcm(nonce, associatedData), aesKey, plaintext.toUint8Array()).await()
        return Sealed(nonce, ciphertext.toByteArray())
    }

    override suspend fun open(
        key: SecretKey,
        sealed: Sealed,
        associatedData: ByteArray,
    ): ByteArray? {
        if (key.bytes.size != SECRET_KEY_BYTES || sealed.nonce.size != NONCE_BYTES) return null
        if (sealed.ciphertext.size < GCM_TAG_BYTES) return null
        return try {
            val aesKey = importAes(key, "decrypt")
            web.subtle.decrypt(gcm(sealed.nonce, associatedData), aesKey, sealed.ciphertext.toUint8Array())
                .await()
                .toByteArray()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun sha256(bytes: ByteArray): ByteArray =
        web.subtle.digest("SHA-256", bytes.toUint8Array()).await().toByteArray()

    override suspend fun sha512(bytes: ByteArray): ByteArray =
        web.subtle.digest("SHA-512", bytes.toUint8Array()).await().toByteArray()

    override suspend fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        computeHmac("SHA-256", key, data)

    override suspend fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray =
        computeHmac("SHA-512", key, data)

    override suspend fun generateSigningKeyPair(algorithm: SignatureAlgorithm): SigningKeyPair {
        val params = signingKeyAlgorithm(algorithm)
        val pair = web.subtle.generateKey(params, true, arrayOf("sign", "verify")).await()
        val publicKey = web.subtle.exportKey("spki", pair.publicKey.unsafeCast<CryptoKey>()).await()
        val privateKey = web.subtle.exportKey("pkcs8", pair.privateKey.unsafeCast<CryptoKey>()).await()
        return algorithm.encodedPair(publicKey.toByteArray(), privateKey.toByteArray())
    }

    override suspend fun sign(
        algorithm: SignatureAlgorithm,
        privateKey: PrivateKey,
        message: ByteArray,
    ): SignatureBytes {
        val encodedKey = algorithm.pkcs8(privateKey.bytes)
        val imported = web.subtle.importKey(
            "pkcs8",
            encodedKey.toUint8Array(),
            signingKeyAlgorithm(algorithm),
            false,
            arrayOf("sign"),
        ).await()
        val signed = web.subtle.sign(signingOperationAlgorithm(algorithm), imported, message.toUint8Array()).await()
        return algorithm.canonicalSignature(signed.toByteArray())
    }

    override suspend fun verify(
        algorithm: SignatureAlgorithm,
        publicKey: PublicKey,
        message: ByteArray,
        signature: SignatureBytes,
    ): Boolean {
        if (!algorithm.accepts(signature.bytes)) return false
        return try {
            val encodedKey = algorithm.spki(publicKey.bytes)
            val imported = web.subtle.importKey(
                "spki",
                encodedKey.toUint8Array(),
                signingKeyAlgorithm(algorithm),
                false,
                arrayOf("verify"),
            ).await()
            web.subtle.verify(
                signingOperationAlgorithm(algorithm),
                imported,
                signature.bytes.toUint8Array(),
                message.toUint8Array(),
            ).await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun computeHmac(hashName: String, key: ByteArray, data: ByteArray): ByteArray {
        val effectiveKey = if (key.isEmpty()) ByteArray(1) else key
        val algorithm = js("({})")
        algorithm.name = "HMAC"
        algorithm.hash = hashName
        val hmacKey = web.subtle.importKey(
            "raw",
            effectiveKey.toUint8Array(),
            algorithm,
            false,
            arrayOf("sign"),
        ).await()
        return web.subtle.sign("HMAC", hmacKey, data.toUint8Array()).await().toByteArray()
    }

    private suspend fun importAes(key: SecretKey, usage: String): CryptoKey {
        val algorithm = js("({})")
        algorithm.name = "AES-GCM"
        return web.subtle.importKey("raw", key.bytes.toUint8Array(), algorithm, false, arrayOf(usage)).await()
    }

    private fun ecAlgorithm(name: String): dynamic {
        val algorithm = js("({})")
        algorithm.name = name
        algorithm.namedCurve = "P-256"
        return algorithm
    }

    private fun signingKeyAlgorithm(algorithm: SignatureAlgorithm): dynamic = when (algorithm) {
        SignatureAlgorithm.ED25519 -> {
            val params = js("({})")
            params.name = "Ed25519"
            params
        }

        SignatureAlgorithm.ES256 -> ecAlgorithm("ECDSA")
    }

    private fun signingOperationAlgorithm(algorithm: SignatureAlgorithm): dynamic = when (algorithm) {
        SignatureAlgorithm.ED25519 -> signingKeyAlgorithm(algorithm)

        SignatureAlgorithm.ES256 -> {
            val params = js("({})")
            params.name = "ECDSA"
            params.hash = "SHA-256"
            params
        }
    }

    private fun gcm(nonce: ByteArray, associatedData: ByteArray): dynamic {
        val algorithm = js("({})")
        algorithm.name = "AES-GCM"
        algorithm.iv = nonce.toUint8Array()
        algorithm.tagLength = 128
        if (associatedData.isNotEmpty()) algorithm.additionalData = associatedData.toUint8Array()
        return algorithm
    }

    private companion object {
        const val MAX_RANDOM_CHUNK = 65_536
    }
}

private fun ByteArray.toUint8Array(): Uint8Array {
    val out = Uint8Array(size)
    val signed = out.unsafeCast<Int8Array>()
    forEachIndexed { index, byte -> signed.asDynamic()[index] = byte }
    return out
}

private fun ArrayBuffer.toByteArray(): ByteArray {
    val view = Uint8Array(this)
    return ByteArray(view.length) { view[it] }
}

private val instance: Crypto by lazy { BrowserWebCrypto() }

actual fun crypto(): Crypto = instance
