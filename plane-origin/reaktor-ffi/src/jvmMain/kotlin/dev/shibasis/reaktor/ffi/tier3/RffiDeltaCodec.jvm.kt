package dev.shibasis.reaktor.ffi.tier3

import dev.shibasis.reaktor.remote.delta.DeltaProgram
import dev.shibasis.reaktor.remote.delta.LegacyDelta
import java.security.MessageDigest

internal object RffiDeltaCodec {
    private const val HEADER_BYTES = 64
    private const val DIGEST_OFFSET = 48
    private const val DIGEST_BYTES = 16

    /** RFFI/1 transports still send the fixed-size format. Negotiated RS_DELTA uses RSDLTA02. */
    fun diffOrNull(oldImage: ByteArray, newImage: ByteArray, variableSize: Boolean = false): ByteArray? =
        if (variableSize) {
            DeltaProgram.diff(oldImage, newImage, ::exactDigest)?.encode()
        } else {
            LegacyDelta.diff(oldImage, newImage, ::canonicalDigest)?.encode()
        }

    fun applyLegacy(image: ByteArray, deltaBytes: ByteArray): ByteArray =
        LegacyDelta.decode(deltaBytes).apply(image, ::canonicalDigest)

    fun apply(image: ByteArray, deltaBytes: ByteArray): ByteArray =
        if (DeltaProgram.matches(deltaBytes)) {
            DeltaProgram.decode(deltaBytes).apply(image, ::exactDigest)
        } else {
            applyLegacy(image, deltaBytes)
        }

    fun applyInPlace(image: ByteArray, deltaBytes: ByteArray) {
        val candidate = apply(image, deltaBytes)
        require(candidate.size == image.size) { "Variable-size delta requires image replacement" }
        candidate.copyInto(image)
    }

    private fun canonicalDigest(image: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(image, 0, DIGEST_OFFSET)
        digest.update(ByteArray(DIGEST_BYTES))
        digest.update(image, HEADER_BYTES, image.size - HEADER_BYTES)
        return digest.digest().copyOf(DIGEST_BYTES)
    }

    private fun exactDigest(image: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(image).copyOf(DIGEST_BYTES)
}
