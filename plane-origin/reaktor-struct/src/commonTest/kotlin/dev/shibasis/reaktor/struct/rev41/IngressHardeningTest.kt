package dev.shibasis.reaktor.struct.rev41

import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.Struct
import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.serialization.ReaktorStructFormat
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable

@Serializable
private data class IngressLeaf(val value: Int)

@Serializable
private data class IngressOuter(val name: String, val leaf: IngressLeaf)

class IngressHardeningTest {
    @Test
    fun verifyExternalRejectsMissingDigestUnknownFeaturesTrailingBytesAndTamperedFingerprints() {
        val valid = Struct.build("IngressRecord") {
            i64("id", 101L)
            str("label", "external-payload")
        }.structBytes()
        assertTrue(BlockVerifier.verifyExternal(valid).ok)

        val noDigest = BlockBuilder(features = 0).finish()
        assertEquals(RsStatus.ERR_DIGEST_MISMATCH, BlockVerifier.verifyExternal(noDigest).code)

        for (unknownBit in intArrayOf(StructSpec.FEAT_TILED_64, StructSpec.FEAT_RS_DELTA, 1 shl 30)) {
            val badFeat = valid.copyOf()
            LittleEndianOps.putI32(badFeat, StructSpec.HDR_OFF_FEATURES, StructSpec.FEAT_CANONICAL_DIGEST or unknownBit)
            seal(badFeat)
            assertEquals(RsStatus.ERR_UNKNOWN_FEATURE, BlockVerifier.verifyExternal(badFeat).code)
        }

        val withTrailing = valid.copyOf(valid.size + 8)
        assertEquals(RsStatus.ERR_BAD_LENGTH, BlockVerifier.verifyExternal(withTrailing).code)

        val badFingerprint = valid.copyOf()
        val shapeOff = (LittleEndianOps.getU32(badFingerprint, StructSpec.HDR_OFF_SHAPE_TABLE_REF) * 8L).toInt()
        val fpOff = shapeOff + StructSpec.SHAPE_OFF_FINGERPRINT
        badFingerprint[fpOff] = (badFingerprint[fpOff].toInt() xor 0xFF).toByte()
        seal(badFingerprint)
        assertEquals(RsStatus.ERR_INVALID_SHAPE, BlockVerifier.verifyExternal(badFingerprint).code)

        assertEquals(
            RsStatus.ERR_BAD_LENGTH,
            BlockVerifier.verifyExternal(valid, RsLimits(maxBytes = (valid.size - 8).toLong())).code,
        )
        assertEquals(
            RsStatus.ERR_BAD_SHAPE_TABLE,
            BlockVerifier.verifyExternal(valid, RsLimits(maxShapes = 0)).code,
        )
        assertEquals(
            RsStatus.ERR_SHAPE_CYCLE,
            BlockVerifier.verifyExternal(valid, RsLimits(maxDepth = 0)).code,
        )
    }

    @Test
    fun blockTemplateVerifyAndRootOffsetRejectsUnknownFeaturesAndStrippedDigest() {
        val templateBuilder = BlockBuilder(features = StructSpec.FEAT_CANONICAL_DIGEST)
        val shape = ShapeDef(
            name = "FastRecord",
            fields = mutableListOf(FieldDef("id", SlotKind.I64)),
        ).also { it.finalizeLayout(emptyList()) }
        val sid = templateBuilder.addShape(shape)
        val template = templateBuilder.snapshotTemplate()

        val writer = BlockBuilder.fromTemplate(template, 256)
        val row = writer.allocHeap(shape.rowSize, shape.alignment)
        writer.setRootRef(sid, row ushr 3)
        writer.putI64(row + shape.fields[0].offset, 1234L)
        val valid = writer.finish()
        assertEquals(row, template.verifyAndRootOffset(valid, sid, verifyDigest = true))

        val strippedDigest = valid.copyOf()
        LittleEndianOps.putI32(strippedDigest, StructSpec.HDR_OFF_FEATURES, 0)
        for (i in 0 until 16) strippedDigest[StructSpec.HDR_OFF_DIGEST + i] = 0
        assertEquals(-1, template.verifyAndRootOffset(strippedDigest, sid, verifyDigest = true))
        assertEquals(row, template.verifyAndRootOffset(strippedDigest, sid, verifyDigest = false))

        val unknownFeature = valid.copyOf()
        LittleEndianOps.putI32(
            unknownFeature,
            StructSpec.HDR_OFF_FEATURES,
            StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_TILED_64,
        )
        seal(unknownFeature)
        assertEquals(-1, template.verifyAndRootOffset(unknownFeature, sid, verifyDigest = true))
        assertEquals(-1, template.verifyAndRootOffset(unknownFeature, sid, verifyDigest = false))
    }

    @Test
    fun reaktorStructFormatEnforcesExternalDigestBoundsNestingAndFeatureFlags() {
        assertFailsWith<IllegalArgumentException> {
            ReaktorStructFormat(features = StructSpec.FEAT_TILED_64)
        }
        assertFailsWith<IllegalArgumentException> {
            ReaktorStructFormat(features = StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_RS_DELTA)
        }

        val format = ReaktorStructFormat()
        val expected = IngressOuter(name = "outer", leaf = IngressLeaf(value = 77))
        val encoded = format.encodeToByteArray(IngressOuter.serializer(), expected)
        assertEquals(expected, format.decodeFromByteArray(IngressOuter.serializer(), encoded))

        val missingDigest = encoded.copyOf()
        LittleEndianOps.putI32(missingDigest, StructSpec.HDR_OFF_FEATURES, 0)
        for (i in 0 until 16) missingDigest[StructSpec.HDR_OFF_DIGEST + i] = 0
        assertFailsWith<IllegalArgumentException> {
            format.decodeFromByteArray(IngressOuter.serializer(), missingDigest)
        }
        val localFormat = ReaktorStructFormat(admission = Admission.LOCAL_FILE)
        assertEquals(expected, localFormat.decodeFromByteArray(IngressOuter.serializer(), missingDigest))

        val unknownFeat = encoded.copyOf()
        LittleEndianOps.putI32(
            unknownFeat,
            StructSpec.HDR_OFF_FEATURES,
            StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_TILED_64,
        )
        seal(unknownFeat)
        assertFailsWith<IllegalArgumentException> {
            format.decodeFromByteArray(IngressOuter.serializer(), unknownFeat)
        }

        val trailing = encoded.copyOf(encoded.size + 8)
        assertFailsWith<IllegalArgumentException> {
            format.decodeFromByteArray(IngressOuter.serializer(), trailing)
        }

        val shallowFormat = ReaktorStructFormat(limits = RsLimits(maxDepth = 1))
        assertFailsWith<IllegalArgumentException> {
            shallowFormat.decodeFromByteArray(IngressOuter.serializer(), encoded)
        }

        val tinyFormat = ReaktorStructFormat(limits = RsLimits(maxBytes = 64L))
        assertFailsWith<IllegalArgumentException> {
            tinyFormat.decodeFromByteArray(IngressOuter.serializer(), encoded)
        }
    }

    private fun seal(bytes: ByteArray) {
        Sha256.blockDigest128(bytes).copyInto(bytes, StructSpec.HDR_OFF_DIGEST)
    }
}
