package dev.shibasis.reaktor.crypto

import dev.whyoleg.cryptography.BinarySize.Companion.bytes
import dev.whyoleg.cryptography.CryptographyAlgorithmId
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.Digest
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.EdDSA
import dev.whyoleg.cryptography.algorithms.HKDF
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.algorithms.SHA512
import dev.whyoleg.cryptography.providers.cryptokit.CryptoKit
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.CancellationException

actual fun crypto(): Crypto = AppleCrypto

private object AppleCrypto : Crypto {
    private val provider = CryptographyProvider.CryptoKit
    private val agreement = provider.get(ECDH)
    private val p256 = EC.Curve.P256
    private val ed = provider.get(EdDSA)
    private val ed25519 = EdDSA.Curve.Ed25519
    private val ecdsa = provider.get(ECDSA)

    override suspend fun randomBytes(count: Int): ByteArray {
        require(count >= 0) { "Random byte count must be non-negative" }
        return if (count == 0) ByteArray(0) else CryptographyRandom.nextBytes(count)
    }

    override suspend fun generateKeyPair(): KeyPair {
        val pair = agreement.keyPairGenerator(p256).generateKey()
        return agreementPair(
            pair.publicKey.encodeToByteArray(EC.PublicKey.Format.DER),
            pair.privateKey.encodeToByteArray(EC.PrivateKey.Format.RAW),
        )
    }

    override suspend fun agree(privateKey: PrivateKey, peer: PublicKey): SharedSecret {
        val own = agreement.privateKeyDecoder(p256)
            .decodeFromByteArray(EC.PrivateKey.Format.RAW, p256Scalar(privateKey.bytes))
        val publicKey = agreement.publicKeyDecoder(p256)
            .decodeFromByteArray(EC.PublicKey.Format.DER, SignatureAlgorithm.ES256.spki(peer.bytes))
        return SharedSecret(own.sharedSecretGenerator().generateSharedSecretToByteArray(publicKey))
    }

    override suspend fun deriveKey(material: ByteArray, info: ByteArray, salt: ByteArray, length: Int): SecretKey {
        require(length in 1..(255 * SHA256_BYTES)) { "HKDF length out of range: $length" }
        val hkdf = provider.get(HKDF).secretDerivation(SHA256, length.bytes, salt, info)
        return SecretKey(hkdf.deriveSecretToByteArray(material))
    }

    private suspend fun cipher(key: SecretKey) =
        provider.get(AES.GCM).keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, key.bytes).cipher()

    override suspend fun seal(key: SecretKey, plaintext: ByteArray, associatedData: ByteArray): Sealed {
        require(key.bytes.size == SECRET_KEY_BYTES) { "AES-256-GCM requires a 32-byte key" }
        val combined = cipher(key).encrypt(plaintext, associatedData)
        return checkNotNull(Sealed.fromBytes(combined)) { "Invalid CryptoKit GCM output" }
    }

    override suspend fun open(key: SecretKey, sealed: Sealed, associatedData: ByteArray): ByteArray? {
        if (key.bytes.size != SECRET_KEY_BYTES || sealed.nonce.size != NONCE_BYTES) return null
        if (sealed.ciphertext.size < GCM_TAG_BYTES) return null
        return authenticated { cipher(key).decrypt(sealed.toBytes(), associatedData) }
    }

    override suspend fun sha256(bytes: ByteArray): ByteArray = provider.get(SHA256).hasher().hash(bytes)

    override suspend fun sha512(bytes: ByteArray): ByteArray = provider.get(SHA512).hasher().hash(bytes)

    override suspend fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = hmac(SHA256, key, data)

    override suspend fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray = hmac(SHA512, key, data)

    private suspend fun hmac(digest: CryptographyAlgorithmId<Digest>, key: ByteArray, data: ByteArray): ByteArray {
        val material = if (key.isEmpty()) ByteArray(1) else key
        val mac = provider.get(HMAC).keyDecoder(digest).decodeFromByteArray(HMAC.Key.Format.RAW, material)
        return mac.signatureGenerator().generateSignature(data)
    }

    override suspend fun generateSigningKeyPair(algorithm: SignatureAlgorithm): SigningKeyPair = when (algorithm) {
        SignatureAlgorithm.ED25519 -> {
            val pair = ed.keyPairGenerator(ed25519).generateKey()
            algorithm.encodedPair(
                pair.publicKey.encodeToByteArray(EdDSA.PublicKey.Format.RAW),
                pair.privateKey.encodeToByteArray(EdDSA.PrivateKey.Format.RAW),
            )
        }

        SignatureAlgorithm.ES256 -> {
            val pair = ecdsa.keyPairGenerator(p256).generateKey()
            algorithm.encodedPair(
                pair.publicKey.encodeToByteArray(EC.PublicKey.Format.DER),
                pair.privateKey.encodeToByteArray(EC.PrivateKey.Format.RAW),
            )
        }
    }

    override suspend fun sign(
        algorithm: SignatureAlgorithm,
        privateKey: PrivateKey,
        message: ByteArray,
    ): SignatureBytes {
        val signer = when (algorithm) {
            SignatureAlgorithm.ED25519 -> ed.privateKeyDecoder(ed25519)
                .decodeFromByteArray(EdDSA.PrivateKey.Format.RAW, ed25519Seed(privateKey.bytes))
                .signatureGenerator()

            SignatureAlgorithm.ES256 -> ecdsa.privateKeyDecoder(p256)
                .decodeFromByteArray(EC.PrivateKey.Format.RAW, p256Scalar(privateKey.bytes))
                .signatureGenerator(SHA256, ECDSA.SignatureFormat.RAW)
        }
        return algorithm.canonicalSignature(signer.generateSignature(message))
    }

    override suspend fun verify(
        algorithm: SignatureAlgorithm,
        publicKey: PublicKey,
        message: ByteArray,
        signature: SignatureBytes,
    ): Boolean {
        if (!algorithm.accepts(signature.bytes)) return false
        return authenticated {
            val spki = algorithm.spki(publicKey.bytes)
            val verifier = when (algorithm) {
                SignatureAlgorithm.ED25519 -> ed.publicKeyDecoder(ed25519)
                    .decodeFromByteArray(EdDSA.PublicKey.Format.DER, spki)
                    .signatureVerifier()

                SignatureAlgorithm.ES256 -> ecdsa.publicKeyDecoder(p256)
                    .decodeFromByteArray(EC.PublicKey.Format.DER, spki)
                    .signatureVerifier(SHA256, ECDSA.SignatureFormat.RAW)
            }
            verifier.tryVerifySignature(message, signature.bytes)
        } ?: false
    }

    private inline fun <T> authenticated(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
