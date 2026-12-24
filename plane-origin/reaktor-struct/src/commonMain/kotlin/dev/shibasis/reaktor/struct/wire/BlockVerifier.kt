package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.bytesAllZero
import dev.shibasis.reaktor.struct.schema.CanonicalShapes
import dev.shibasis.reaktor.struct.schema.RsError
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.availableFeatures
import dev.shibasis.reaktor.struct.schema.supportedMinor
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.StructSpec

/** Verifies structural invariants before a caller interprets the block. */
object BlockVerifier {
    fun parseShapes(image: ByteArray, imgLen: Int = image.size): Pair<List<ShapeDef>, RsError> {
        if (imgLen !in StructSpec.HDR_SIZE_BYTES..image.size) {
            return emptyList<ShapeDef>() to RsError(RsStatus.ERR_BAD_LENGTH, 0)
        }
        return parse {
            ShapeTable(image, imgLen, metadataOwnership(imgLen)).read(StructSpec.MAX_SHAPES)
        }
    }

    /** Checks the canonical digest when one is present. */
    fun verify(image: ByteArray, limits: RsLimits = RsLimits()): RsError =
        verifyShapes(image, limits, DigestCheck.IF_PRESENT).second

    /** Requires a canonical digest when [verifyDigest] is true. */
    fun verify(image: ByteArray, limits: RsLimits = RsLimits(), verifyDigest: Boolean): RsError =
        verifyShapes(image, limits, if (verifyDigest) DigestCheck.REQUIRED else DigestCheck.SKIP).second

    /**
     * Strict external ingress verification: requires canonical digest, exact image length,
     * known feature bits, bounded nesting/shape/size limits, and recomputed canonical fingerprints.
     */
    fun verifyExternal(image: ByteArray, limits: RsLimits = RsLimits()): RsError =
        verifyShapes(
            image = image,
            limits = limits,
            digest = DigestCheck.REQUIRED,
            requireExactLength = true,
            verifyFingerprints = true,
        ).second

    internal fun verifyOwned(image: ByteArray, limits: RsLimits, requireDigest: Boolean): RsError =
        verifyShapes(
            image, limits, if (requireDigest) DigestCheck.REQUIRED else DigestCheck.IF_PRESENT,
            requireExactLength = true, verifyFingerprints = true,
        ).second

    internal fun verifyShapes(
        image: ByteArray,
        limits: RsLimits,
        digest: DigestCheck,
        requireExactLength: Boolean = false,
        verifyFingerprints: Boolean = true,
    ): Pair<List<ShapeDef>, RsError> = parse {
        if (limits.maxShapes < 0) rejectWire(RsStatus.ERR_BAD_SHAPE_TABLE, StructSpec.HDR_OFF_SHAPE_COUNT.toLong())
        if (limits.maxDepth < 0) {
            rejectWire(RsStatus.ERR_SHAPE_CYCLE, StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
        }
        val header = ImageHeader.read(image, limits, digest, requireExactLength)
        val owned = metadataOwnership(header.length)
        val shapes = ShapeTable(image, header.length, owned).read(limits.maxShapes)
        val maxDepth = minOf(limits.maxDepth, MAX_DEPTH)
        val layouts = shapes.map { RowLayout.compile(it, shapes) }
        if (!ShapeTraversal.valid(shapes, maxDepth)) {
            rejectWire(RsStatus.ERR_SHAPE_CYCLE, StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
        }
        if (verifyFingerprints && !CanonicalShapes.fingerprintsMatch(shapes)) {
            rejectWire(RsStatus.ERR_INVALID_SHAPE, StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
        }
        val session = VerifierSession(image, ImagePayload(image, header, owned), maxDepth, shapes, layouts)
        session.verifyAny(StructSpec.HDR_OFF_ROOT_ANY, 0)
        shapes
    }

    private fun metadataOwnership(length: Int): OwnershipBitmap =
        OwnershipBitmap(length.toLong()).also { it.claim(0L, StructSpec.HDR_SIZE_BYTES.toLong()) }

    private inline fun parse(read: () -> List<ShapeDef>): Pair<List<ShapeDef>, RsError> =
        try {
            read() to RsError.OK
        } catch (fault: WireFault) {
            emptyList<ShapeDef>() to fault.error
        }

    private const val MAX_DEPTH = 64
}

internal enum class DigestCheck { IF_PRESENT, REQUIRED, SKIP }

internal class WireFault(val error: RsError) : RuntimeException()

internal fun rejectWire(status: RsStatus, offset: Long): Nothing = throw WireFault(RsError(status, offset))

internal data class ImageHeader(val length: Int, val features: Int) {
    companion object {
        fun read(
            image: ByteArray,
            limits: RsLimits,
            digest: DigestCheck,
            requireExactLength: Boolean = false,
        ): ImageHeader {
            if (image.size < StructSpec.HDR_SIZE_BYTES) rejectWire(RsStatus.ERR_BAD_LENGTH, 0)
            for (index in StructSpec.MAGIC_BYTES.indices) {
                if (image[index] != StructSpec.MAGIC_BYTES[index]) rejectWire(RsStatus.ERR_BAD_MAGIC, 0)
            }
            val major = LittleEndianOps.getU16(image, StructSpec.HDR_OFF_MAJOR)
            val minor = LittleEndianOps.getU16(image, StructSpec.HDR_OFF_MINOR)
            if (major != StructSpec.MAJOR_VERSION || !supportedMinor(minor)) {
                rejectWire(RsStatus.ERR_UNSUPPORTED_VERSION, StructSpec.HDR_OFF_MAJOR.toLong())
            }
            val features = LittleEndianOps.getI32(image, StructSpec.HDR_OFF_FEATURES)
            if (features and availableFeatures(minor).inv() != 0) {
                rejectWire(RsStatus.ERR_UNKNOWN_FEATURE, StructSpec.HDR_OFF_FEATURES.toLong())
            }
            val length = LittleEndianOps.getI64(image, StructSpec.HDR_OFF_IMAGE_LENGTH)
            val maxLength = minOf(image.size.toLong(), limits.maxBytes, StructSpec.MAX_IMAGE_BYTES)
            if (length !in StructSpec.HDR_SIZE_BYTES.toLong()..maxLength || length and 7L != 0L) {
                rejectWire(RsStatus.ERR_BAD_LENGTH, StructSpec.HDR_OFF_IMAGE_LENGTH.toLong())
            }
            if (requireExactLength && length != image.size.toLong()) {
                rejectWire(RsStatus.ERR_BAD_LENGTH, StructSpec.HDR_OFF_IMAGE_LENGTH.toLong())
            }
            checkDigest(image, length.toInt(), features, digest)
            return ImageHeader(length.toInt(), features)
        }

        private fun checkDigest(image: ByteArray, length: Int, features: Int, digest: DigestCheck) {
            val offset = StructSpec.HDR_OFF_DIGEST
            if (features and StructSpec.FEAT_CANONICAL_DIGEST == 0) {
                if (digest == DigestCheck.REQUIRED) rejectWire(RsStatus.ERR_DIGEST_MISMATCH, offset.toLong())
                if (!bytesAllZero(image, offset, 16)) rejectWire(RsStatus.ERR_NONZERO_RESERVED, offset.toLong())
                return
            }
            if (digest == DigestCheck.SKIP) return
            val expected = Sha256.blockDigest128(image, length)
            if (expected.indices.any { image[offset + it] != expected[it] }) {
                rejectWire(RsStatus.ERR_DIGEST_MISMATCH, offset.toLong())
            }
        }
    }
}
