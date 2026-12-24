package dev.shibasis.reaktor.struct.delta

import dev.shibasis.reaktor.remote.delta.DeltaDigestMismatch
import dev.shibasis.reaktor.remote.delta.DeltaProgram
import dev.shibasis.reaktor.remote.delta.LegacyDelta
import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.schema.RsError
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockVerifier

data class DeltaPatchEntry(val offset8b: Int, val bytes: ByteArray)

class RsDelta private constructor(
    baseDigest: ByteArray,
    newDigest: ByteArray,
    patches: List<DeltaPatchEntry>,
    private val program: DeltaProgram?,
) {
    constructor(baseDigest: ByteArray, newDigest: ByteArray, patches: List<DeltaPatchEntry>) :
        this(baseDigest, newDigest, patches, null)

    private val baseHash = baseDigest.copyOf()
    private val resultHash = newDigest.copyOf()
    private val edits = patches.map { it.copy(bytes = it.bytes.copyOf()) }
    val baseDigest: ByteArray get() = baseHash.copyOf()
    val newDigest: ByteArray get() = resultHash.copyOf()
    val patches: List<DeltaPatchEntry> get() = edits.map { it.copy(bytes = it.bytes.copyOf()) }

    fun encode(): ByteArray = program?.encode() ?: legacy().encode()

    internal fun candidate(image: ByteArray, maxBytes: Long): ByteArray {
        require(image.size <= maxBytes)
        return program?.apply(image, ::exactDigest, maxBytes) ?: legacy().apply(image, ::canonicalDigest)
    }

    internal fun changedRanges(): List<LongRange> = program?.changedRanges() ?: buildList {
        add(StructSpec.HDR_OFF_DIGEST.toLong() until StructSpec.HDR_SIZE_BYTES.toLong())
        for (patch in edits) {
            val offset = patch.offset8b * 8L
            add(offset until offset + patch.bytes.size)
        }
    }

    /** The original bytes remain available when validation or result-digest verification fails. */
    fun apply(image: ByteArray): Pair<ByteArray?, RsError> = try {
        val limits = RsLimits()
        val candidate = candidate(image, limits.maxBytes)
        val status = BlockVerifier.verifyOwned(candidate, limits, requireDigest = false)
        candidate.takeIf { status.ok } to status
    } catch (failure: DeltaDigestMismatch) {
        null to RsError(
            RsStatus.ERR_DIGEST_MISMATCH,
            StructSpec.HDR_OFF_DIGEST.toLong(),
            message = failure.message.orEmpty(),
        )
    } catch (failure: IllegalArgumentException) {
        null to RsError(RsStatus.ERR_INVALID_DELTA, message = failure.message.orEmpty())
    }

    fun applyInPlace(image: ByteArray): RsError {
        val (candidate, error) = apply(image)
        if (candidate == null) return error
        if (candidate.size != image.size) return RsError(RsStatus.ERR_INVALID_DELTA)
        candidate.copyInto(image)
        return RsError.OK
    }

    private fun legacy(): LegacyDelta =
        LegacyDelta(baseHash, resultHash, edits.map { LegacyDelta.Patch(it.offset8b, it.bytes) })

    companion object {
        /** Uses the legacy representation for compatible fixed-size patches and RSDLTA02 for general edits. */
        fun diff(oldImage: ByteArray, newImage: ByteArray): RsDelta? =
            LegacyDelta.diff(oldImage, newImage, ::canonicalDigest)?.let(::fromLegacy) ?: diffV2(oldImage, newImage)

        fun diffV2(oldImage: ByteArray, newImage: ByteArray): RsDelta? =
            DeltaProgram.diff(oldImage, newImage, ::exactDigest)?.let(::fromProgram)

        internal fun decodeV2(data: ByteArray, limits: RsLimits): RsDelta =
            fromProgram(DeltaProgram.decode(data, limits.maxBytes))

        fun decode(data: ByteArray): Pair<RsDelta?, RsError> = try {
            val delta = if (DeltaProgram.matches(data)) {
                fromProgram(DeltaProgram.decode(data))
            } else {
                fromLegacy(LegacyDelta.decode(data))
            }
            delta to RsError.OK
        } catch (failure: IllegalArgumentException) {
            null to RsError(RsStatus.ERR_INVALID_DELTA, message = failure.message.orEmpty())
        }

        private fun fromProgram(program: DeltaProgram): RsDelta =
            RsDelta(program.baseDigest, program.resultDigest, emptyList(), program)

        private fun fromLegacy(delta: LegacyDelta): RsDelta {
            val patches = delta.patches.map { DeltaPatchEntry(it.offsetUnits, it.bytes) }
            return RsDelta(delta.baseDigest, delta.resultDigest, patches)
        }

        private fun canonicalDigest(image: ByteArray): ByteArray = Sha256.blockDigest128(image)
        private fun exactDigest(image: ByteArray): ByteArray = Sha256.hash(image).copyOf(16)
    }
}
