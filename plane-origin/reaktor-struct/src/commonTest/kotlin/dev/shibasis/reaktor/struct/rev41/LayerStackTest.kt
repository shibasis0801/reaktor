package dev.shibasis.reaktor.struct.rev41

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.layer.LayerRoot
import dev.shibasis.reaktor.struct.layer.LayerRow
import dev.shibasis.reaktor.struct.layer.StackManifest
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LayerStackTest {
    @Test
    fun stackedQueriesAgreeWithFlattenedImage() {
        val baseRows = List(96) { index -> LayerRow(index.toULong(), listOf((index + 10).toULong()), index) }
        val base = LayerRoot.build(baseRows + LayerRow(ULong.MAX_VALUE, listOf(1uL), 96))
        val addition = LayerRoot.build(
            listOf(
                LayerRow(1u, listOf(222uL, 500uL), 0),
                LayerRow(16u, emptyList(), 1),
                LayerRow(20u, listOf(10uL), 1),
                LayerRow(35u, emptyList(), 2),
                LayerRow(110u, listOf(200uL), 3),
                LayerRow(ULong.MAX_VALUE, listOf(99uL), 4),
            ),
            deadUnits = setOf(1),
        )
        val stack = StackManifest(listOf(base, addition).map { assertNotNull(LayerRoot.admit(it.bytes)) })
        val flattened = assertNotNull(LayerRoot.admit(stack.flatten().bytes))
        for (hash in (0..128).map(Int::toULong) + ULong.MAX_VALUE) {
            assertEquals(stack.query(hash), flattened.query(hash), "symbol $hash")
        }
        assertNull(stack.query(16u))
        assertNull(stack.query(20u))
        assertEquals(emptyList(), stack.query(35u))
        assertEquals(listOf(222uL, 500uL), stack.query(1u))
        assertEquals(listOf(99uL), stack.query(ULong.MAX_VALUE))
    }

    @Test
    fun rejectsDuplicateSymbolsAndInvalidDeadUnits() {
        val row = LayerRow(1u, emptyList(), 0)
        assertFailsWith<IllegalArgumentException> { LayerRoot.build(listOf(row, row)) }
        assertFailsWith<IllegalArgumentException> { LayerRoot.build(listOf(row), setOf(1)) }
        assertEquals(0, StackManifest(emptyList()).flatten().size)
    }

    @Test
    fun rejectsMembershipBitsThatDisagreeWithVerifiedSymbols() {
        val bytes = LayerRoot.build(listOf(LayerRow(1u, emptyList(), 0))).bytes
        val (shapes, error) = BlockVerifier.parseShapes(bytes)
        assertEquals(true, error.ok)
        val row = (LittleEndianOps.getU32(bytes, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8).toInt()
        val membership = shapes.single().fieldOffset("membership")
        val bits = (LittleEndianOps.getU32(bytes, row + membership) * 8).toInt()
        bytes[bits] = (bytes[bits].toInt() xor 1).toByte()
        Sha256.blockDigest128(bytes).copyInto(bytes, StructSpec.HDR_OFF_DIGEST)
        assertNull(LayerRoot.admit(bytes))
    }
}
