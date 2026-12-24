package dev.shibasis.reaktor.crypto

private val p256PrivatePrefix =
    "3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420".hexToByteArray()
private val p256WithPoint =
    "308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420".hexToByteArray()
private val pointHeader = "a144034200".hexToByteArray()
private val edWithPoint = "3051020101300506032b657004220420".hexToByteArray()
private val edPointHeader = "812100".hexToByteArray()

/** Keep SPKI on the wire. Raw inputs are accepted only in the selected algorithm's fixed-width form. */
internal fun SignatureAlgorithm.spki(bytes: ByteArray): ByteArray = when (this) {
    SignatureAlgorithm.ED25519 -> Ed25519SpkiPrefix + bytes.rawKey(Ed25519SpkiPrefix, ED25519_PUBLIC_KEY_BYTES)

    SignatureAlgorithm.ES256 -> {
        val point = bytes.rawKey(P256SpkiPrefix, P256_UNCOMPRESSED_POINT_BYTES)
        require(point.first() == 4.toByte()) { "Expected an uncompressed P-256 point" }
        P256SpkiPrefix + point
    }
}

/** One PKCS#8 representation per secret, independent of whether a provider embeds a redundant public key. */
internal fun SignatureAlgorithm.pkcs8(bytes: ByteArray): ByteArray = when (this) {
    SignatureAlgorithm.ED25519 -> Ed25519Pkcs8Prefix + ed25519Seed(bytes)
    SignatureAlgorithm.ES256 -> p256PrivatePrefix + p256Scalar(bytes)
}

internal fun SignatureAlgorithm.encodedPair(publicBytes: ByteArray, privateBytes: ByteArray): SigningKeyPair =
    SigningKeyPair(this, PublicKey(spki(publicBytes)), PrivateKey(pkcs8(privateBytes)))

internal fun agreementPair(publicBytes: ByteArray, privateBytes: ByteArray): KeyPair {
    val publicKey = PublicKey(SignatureAlgorithm.ES256.spki(publicBytes))
    val privateKey = PrivateKey(SignatureAlgorithm.ES256.pkcs8(privateBytes))
    return KeyPair(publicKey to privateKey)
}

internal fun p256Scalar(bytes: ByteArray): ByteArray {
    val end = p256WithPoint.size + P256_SCALAR_BYTES
    val scalar = if (bytes.size == end + pointHeader.size + P256_UNCOMPRESSED_POINT_BYTES) {
        require(bytes.matchesAt(p256WithPoint) && bytes.matchesAt(pointHeader, end))
        require(bytes[end + pointHeader.size] == 4.toByte())
        bytes.copyOfRange(p256WithPoint.size, end)
    } else {
        bytes.rawKey(p256PrivatePrefix, P256_SCALAR_BYTES)
    }
    require(isP256Scalar(scalar, 0)) { "Invalid P-256 private scalar" }
    return scalar
}

internal fun ed25519Seed(bytes: ByteArray): ByteArray {
    val end = edWithPoint.size + ED25519_SEED_BYTES
    if (bytes.size != end + edPointHeader.size + ED25519_PUBLIC_KEY_BYTES) {
        return bytes.rawKey(Ed25519Pkcs8Prefix, ED25519_SEED_BYTES)
    }
    require(bytes.matchesAt(edWithPoint) && bytes.matchesAt(edPointHeader, end))
    return bytes.copyOfRange(edWithPoint.size, end)
}

private fun ByteArray.rawKey(prefix: ByteArray, width: Int): ByteArray {
    if (size == width) return this
    require(size == prefix.size + width && matchesAt(prefix)) { "Unexpected key encoding or algorithm" }
    return copyOfRange(prefix.size, size)
}

private fun ByteArray.matchesAt(prefix: ByteArray, start: Int = 0): Boolean =
    prefix.indices.all { this[start + it] == prefix[it] }
