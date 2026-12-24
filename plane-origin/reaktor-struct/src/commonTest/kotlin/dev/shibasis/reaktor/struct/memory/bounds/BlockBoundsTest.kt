package dev.shibasis.reaktor.struct.memory.bounds

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.BlockRange
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlockBoundsTest {
    @Test
    fun rowAndReferenceChecksPrecedeNarrowing() {
        val range = BlockRange(128)
        range.rows(64, 4, 16, 8, 8)
        range.check(128, 0)
        assertFailsWith<IllegalArgumentException> { range.check(Long.MAX_VALUE, 2) }
        assertFailsWith<IllegalArgumentException> { range.check(0, -1) }
        assertFailsWith<IllegalArgumentException> { range.rows(64, Int.MAX_VALUE, Int.MAX_VALUE, 0, 8) }
        assertFailsWith<IllegalArgumentException> { range.rows(64, 1, 16, 9, 8) }
        assertFailsWith<IllegalArgumentException> { range.rows(64, -1, 16, 0, 1) }
        assertFailsWith<IllegalArgumentException> { range.array(1) }
        assertFailsWith<IllegalArgumentException> { range.reference(Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { BlockBuilder().allocArray(Int.MAX_VALUE, 16, 8) }
        assertFailsWith<IllegalArgumentException> { BlockBuilder().allocHeap(Int.MAX_VALUE) }
    }

    @Test
    fun truncatedAndResealedOversizeInputsFailClosed() {
        val builder = BlockBuilder()
        builder.writeShapeTable()
        val (start, ref) = builder.allocArray(3, 4, 4)
        builder.setRootArray(SlotKind.I32, 0, ref)
        val image = builder.finish()
        assertTrue(BlockVerifier.verifyExternal(image).ok)
        for (end in image.indices) assertFalse(BlockVerifier.verifyExternal(image.copyOf(end)).ok)
        assertFalse(BlockVerifier.verifyExternal(image + ByteArray(8)).ok)
        assertFalse(BlockVerifier.verifyExternal(image, RsLimits(maxBytes = image.size - 1L)).ok)
        assertFalse(BlockVerifier.verifyExternal(image, RsLimits(maxDepth = -1)).ok)
        for (offset in listOf(start - 8, start - 4, StructSpec.HDR_OFF_ROOT_ANY + 8)) {
            for (n in listOf(-1, Int.MIN_VALUE, Int.MAX_VALUE)) {
                val bad = image.copyOf()
                LittleEndianOps.putI32(bad, offset, n)
                Sha256.blockDigest128(bad).copyInto(bad, StructSpec.HDR_OFF_DIGEST)
                assertFalse(BlockVerifier.verifyExternal(bad).ok)
            }
        }
        LittleEndianOps.putU16(image, StructSpec.HDR_OFF_MINOR, StructSpec.MINOR_VERSION + 1)
        assertEquals(RsStatus.ERR_UNSUPPORTED_VERSION, BlockVerifier.verifyExternal(image).code)
    }
}
