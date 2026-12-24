package dev.shibasis.reaktor.struct.rev41

import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.BlockTemplate
import dev.shibasis.reaktor.struct.Struct
import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdmissionTest {
    @Test
    fun remoteRecomputesFingerprintsEvenWhenTheBlockDigestMatches() {
        val bytes = Struct.build("Record") { i64("key", 7) }.structBytes()
        assertNotNull(BlockTemplate.admit(bytes, 1, Admission.REMOTE))
        val shape = shapeOffset(bytes)
        val fingerprint = shape + StructSpec.SHAPE_OFF_FINGERPRINT
        bytes[fingerprint] = (bytes[fingerprint].toInt() xor 1).toByte()
        seal(bytes)
        assertNotNull(BlockTemplate.admit(bytes, 1, Admission.LOCAL_FILE))
        assertNull(BlockTemplate.admit(bytes, 1, Admission.REMOTE))
        assertNull(BlockTemplate.admit(bytes, 2, Admission.LOCAL_FILE))
    }

    @Test
    fun verifiedArrayLengthsUseUnsignedReferencesAndAnOwnedSnapshot() {
        val block = BlockBuilder()
        val (_, ref) = block.allocArray(2, 8, 8)
        block.setRootArray(SlotKind.I64, 0, ref)
        val bytes = block.finish()
        val verified = assertNotNull(BlockTemplate.admit(bytes, 0, Admission.REMOTE))
        bytes.fill(0)
        verified.bytes.fill(0)
        assertEquals(2, verified.arrayLength(ref, 8))
        assertFailsWith<IllegalArgumentException> { verified.arrayLength(ref + 0x2000_0000, 8) }
        assertFailsWith<IllegalArgumentException> { verified.arrayLength(ref, Int.MAX_VALUE) }
    }

    @Test
    fun rejectsUnknownFeaturesMissingDigestAndOversizedRows() {
        val legacy = BlockBuilder(features = 0).finish()
        assertTrue(BlockVerifier.verify(legacy).ok)
        assertEquals(RsStatus.ERR_DIGEST_MISMATCH, BlockVerifier.verify(legacy, verifyDigest = true).code)
        assertNotNull(BlockTemplate.admit(legacy, 0, Admission.LOCAL_FILE))
        assertNull(BlockTemplate.admit(legacy, 0, Admission.REMOTE))
        val unknown = legacy.copyOf()
        LittleEndianOps.putI32(unknown, StructSpec.HDR_OFF_FEATURES, 1 shl 31)
        assertEquals(RsStatus.ERR_UNKNOWN_FEATURE, BlockVerifier.verify(unknown).code)
        val record = Struct.build("Record") { i64("key", 7) }.structBytes()
        LittleEndianOps.putI32(record, shapeOffset(record) + StructSpec.SHAPE_OFF_ROW_SIZE, 0x7fff_fff8)
        seal(record)
        assertEquals(RsStatus.ERR_INVALID_SHAPE, BlockVerifier.verify(record).code)
    }

    @Test
    fun canonicalMapWriterOrdersKeysAndVerifierRejectsAnUnsortedMap() {
        val valid = Struct.build("MapRecord") {
            i64Map("entries", linkedMapOf("z" to 1, "a" to 2, "𐀀" to 3, "é" to 4))
        }.structBytes()
        assertNotNull(BlockTemplate.admit(valid, 1, Admission.REMOTE))
        val builder = BlockBuilder()
        val (entries, ref) = builder.allocMap(2, 24, 8)
        builder.writeStr16(entries, "z")
        builder.writeStr16(entries + 24, "a")
        builder.setRootMap(SlotKind.I64, 0, ref)
        assertEquals(RsStatus.ERR_DUPLICATE_MAP_KEY, BlockVerifier.verify(builder.finish()).code)
    }

    private fun shapeOffset(bytes: ByteArray): Int =
        (LittleEndianOps.getU32(bytes, StructSpec.HDR_OFF_SHAPE_TABLE_REF) * 8L).toInt()

    private fun seal(bytes: ByteArray) {
        Sha256.blockDigest128(bytes).copyInto(bytes, StructSpec.HDR_OFF_DIGEST)
    }
}
