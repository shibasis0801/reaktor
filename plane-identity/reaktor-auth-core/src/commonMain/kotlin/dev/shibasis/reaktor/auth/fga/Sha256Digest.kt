package dev.shibasis.reaktor.auth.fga

import dev.shibasis.reaktor.core.digest.Sha256

/**
 * Pure-KMP RFC 6234 SHA-256 digest used synchronously by [FgaDigest] across all targets.
 */
internal object Sha256Digest {
    fun digestHex(input: ByteArray): String = Sha256.hex(input)

    fun digest(input: ByteArray): ByteArray = Sha256.digest(input)

    fun toHex(bytes: ByteArray): String = Sha256.toLowerHex(bytes)
}
