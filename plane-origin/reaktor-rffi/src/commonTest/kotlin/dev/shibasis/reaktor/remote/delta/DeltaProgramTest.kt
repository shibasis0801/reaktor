package dev.shibasis.reaktor.remote.delta

import dev.shibasis.reaktor.remote.protocol.WireBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DeltaProgramTest {
    @Test
    fun relocatesUnsignedReferenceWordsAcrossLiteralAndCopyBoundaries() {
        val base = ByteArray(64)
        WireBytes.put32(base, 0, 10)
        val expected = ByteArray(64)
        WireBytes.put32(expected, 0, 8)
        WireBytes.put32(expected, 4, 6)
        val steps = listOf(
            DeltaOp.Copy(0, 2),
            DeltaOp.Literal(0, 6),
            DeltaOp.Zero(56),
            DeltaOp.Reloc(0, 8, threshold = 8, signedDelta = -2),
        )
        val program = DeltaProgram(64, 64, hash(base), hash(expected), steps, byteArrayOf(0, 0, 6, 0, 0, 0))
        val wire = program.encode()
        assertEquals(184, wire.size)
        assertContentEquals("RSDLTA02".encodeToByteArray(), wire.copyOfRange(0, 8))
        assertEquals(24, WireBytes.u16(wire, 60))
        assertEquals(listOf(2L..7L, 8L..63L, 0L..7L), DeltaProgram.decode(wire).changedRanges())
        assertContentEquals(expected, DeltaProgram.decode(wire).apply(base, ::hash))
        assertEquals(10, WireBytes.i32(base, 0))
    }

    @Test
    fun invalidRangeAndReferenceOverflowAreRejectedWithNoBaseMutation() {
        val base = ByteArray(64)
        WireBytes.put32(base, 0, -1)
        val digest = hash(base)
        val overflow = DeltaProgram(
            64, 64, digest, digest, listOf(DeltaOp.Copy(0, 64), DeltaOp.Reloc(0, 4, 0, 1)), byteArrayOf(),
        )
        assertFailsWith<IllegalArgumentException> { overflow.apply(base, ::hash) }
        assertEquals(0xffff_ffffL, WireBytes.u32(base, 0))
        val encoded = DeltaProgram(64, 64, digest, digest, listOf(DeltaOp.Copy(0, 64)), byteArrayOf()).encode()
        WireBytes.put64(encoded, 88, Long.MAX_VALUE)
        assertFailsWith<IllegalArgumentException> { DeltaProgram.decode(encoded) }
    }

    @Test
    fun shiftedCopiesInvalidateTheDestinationAndLimitsApplyDuringDecode() {
        val base = ByteArray(128) { it.toByte() }
        val steps = listOf(DeltaOp.Copy(0, 64), DeltaOp.Copy(0, 64), DeltaOp.Copy(64, 64))
        val program = DeltaProgram(128, 192, hash(base), hash(base), steps, byteArrayOf())
        val bytes = program.encode()
        assertFailsWith<IllegalArgumentException> { DeltaProgram.decode(bytes, maxBytes = 191) }
        val decoded = DeltaProgram.decode(bytes, maxBytes = 192)
        assertEquals(listOf(64L..127L, 128L..191L), decoded.changedRanges())
        assertContentEquals(base.copyOfRange(0, 64) + base, decoded.apply(base, ::hash))
        val padded = DeltaProgram(128, 128, hash(base), hash(base), listOf(DeltaOp.Copy(0, 128)), ByteArray(129))
        assertFailsWith<IllegalArgumentException> { DeltaProgram.decode(padded.encode(), maxBytes = 128) }
        assertFailsWith<IllegalArgumentException> { padded.apply(base, ::hash, maxBytes = 128) }
    }

    private fun hash(bytes: ByteArray): ByteArray = bytes.copyOfRange(0, 16)
}
