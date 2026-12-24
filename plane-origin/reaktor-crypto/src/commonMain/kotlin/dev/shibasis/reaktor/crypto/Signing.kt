package dev.shibasis.reaktor.crypto

import kotlin.jvm.JvmInline

enum class SignatureAlgorithm {
    ED25519,
    ES256,
}

@JvmInline
value class SignatureBytes(val bytes: ByteArray)

data class SigningKeyPair(
    val algorithm: SignatureAlgorithm,
    val publicKey: PublicKey,
    val privateKey: PrivateKey,
)

const val SHA256_BYTES: Int = 32
const val SHA512_BYTES: Int = 64
const val GCM_TAG_BYTES: Int = 16
const val ED25519_PUBLIC_KEY_BYTES: Int = 32
const val ED25519_SEED_BYTES: Int = 32
const val ED25519_SIGNATURE_BYTES: Int = 64
const val ES256_SIGNATURE_BYTES: Int = 64
const val P256_SCALAR_BYTES: Int = 32
const val P256_UNCOMPRESSED_POINT_BYTES: Int = 65

internal val Ed25519SpkiPrefix = byteArrayOf(
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
)

internal val Ed25519Pkcs8Prefix = byteArrayOf(
    0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70,
    0x04, 0x22, 0x04, 0x20,
)

internal val P256SpkiPrefix = byteArrayOf(
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d,
    0x02, 0x01, 0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03,
    0x01, 0x07, 0x03, 0x42, 0x00,
)

private val Ed25519OrderLittleEndian = intArrayOf(
    0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58,
    0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14,
    0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 0, 0, 0, 0, 0x10,
)

/** Validates RFC 8032 §5.1.7 canonical scalar `0 <= S < L` for the 32-byte S component. */
internal fun isCanonicalEd25519Scalar(signature: ByteArray, offset: Int = 32): Boolean {
    if (signature.size < offset + 32) return false
    for (index in 31 downTo 0) {
        val current = signature[offset + index].toInt() and 0xFF
        val limit = Ed25519OrderLittleEndian[index]
        if (current < limit) return true
        if (current > limit) return false
    }
    return false
}

private val p256Order = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551".hexToByteArray()
private val halfOrder = "7fffffff800000007fffffffffffffffde737d56d38bcf4279dce5617e3192a8".hexToByteArray()

/** RFC 7515 peers can send either S, but every signer here emits the unique low-S representative. */
internal fun SignatureAlgorithm.accepts(signature: ByteArray): Boolean = when (this) {
    SignatureAlgorithm.ED25519 -> signature.size == ED25519_SIGNATURE_BYTES && isCanonicalEd25519Scalar(signature)

    SignatureAlgorithm.ES256 ->
        signature.size == ES256_SIGNATURE_BYTES &&
            isP256Scalar(signature, 0) && isP256Scalar(signature, P256_SCALAR_BYTES)
}

internal fun SignatureAlgorithm.canonicalSignature(bytes: ByteArray): SignatureBytes {
    require(accepts(bytes)) { "Invalid signature returned by provider" }
    if (this != SignatureAlgorithm.ES256 || bytes.compareScalar(P256_SCALAR_BYTES, halfOrder) <= 0) {
        return SignatureBytes(bytes)
    }
    val normalized = bytes.copyOf()
    var borrow = 0
    for (index in p256Order.indices.reversed()) {
        val position = P256_SCALAR_BYTES + index
        val difference = p256Order.unsigned(index) - bytes.unsigned(position) - borrow
        normalized[position] = difference.toByte()
        borrow = difference ushr 31
    }
    return SignatureBytes(normalized)
}

internal fun isP256Scalar(bytes: ByteArray, offset: Int): Boolean {
    var nonZero = 0
    for (index in 0 until P256_SCALAR_BYTES) nonZero = nonZero or bytes.unsigned(offset + index)
    return nonZero != 0 && bytes.compareScalar(offset, p256Order) < 0
}

private fun ByteArray.compareScalar(offset: Int, bound: ByteArray): Int {
    for (index in bound.indices) {
        val difference = unsigned(offset + index) - bound.unsigned(index)
        if (difference != 0) return difference
    }
    return 0
}

private fun ByteArray.unsigned(index: Int) = this[index].toInt() and 0xff
