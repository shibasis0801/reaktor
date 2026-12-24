package dev.shibasis.reaktor.remote.wire

import dev.shibasis.reaktor.remote.delta.LegacyDelta
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class EnvelopeConformanceTest {
    @Test
    fun headerAndOperationIdentityAreByteExactAcrossTargets() {
        val header = RffiHeader(1, 32, 0x12345678, -2, 1)
        val bytes = ByteArray(16)
        Envelope.write(bytes, header)
        assertContentEquals(byteArrayOf(82, 70, 17, 32, 120, 86, 52, 18, -2, -1, -1, -1, 1, 0, 0, 0), bytes)
        assertEquals(header, Envelope.read(bytes))
        assertEquals(0xc24229dd.toInt(), Envelope.operationId("δ/😀"))
        assertEquals(0x80, Envelope.LEGACY_CREDIT_FLOW)
        assertEquals(0x80, RffiProtocol.FLAG_EXT)
        assertFailsWith<IllegalArgumentException> { Envelope.read(bytes, Int.MAX_VALUE) }
        bytes[2] = 33
        assertFailsWith<IllegalArgumentException> { Envelope.read(bytes) }
    }

    @Test
    fun wholeAnswerReferencesCannotSmuggleSelectorsOrPadding() {
        val wire = byteArrayOf(1, 0, 0, 0, -1, -1, 0, 0)
        assertContentEquals(wire, Envelope.wholeParent(1))
        assertEquals(1, Envelope.wholeParentId(wire))
        for (index in listOf(0, 4, 5, 6, 7)) {
            assertNull(Envelope.wholeParentId(wire.copyOf().apply { this[index] = if (index == 0) 0 else 2 }))
        }
        assertNull(Envelope.wholeParentId(wire + 0.toByte()))
        assertNull(Envelope.wholeParentId(wire.copyOf(7)))
        val slice = requireNotNull(Envelope.parent(byteArrayOf(1, 0, 0, 0, 1, 0, 2, 0)))
        assertContentEquals(byteArrayOf(3, 4), slice.select(byteArrayOf(2, 3, 4)))
        assertNull(slice.select(byteArrayOf(2, 3)))
    }

    @Test
    fun legacyDeltasRejectUnalignedOverlappingAndVariablePrograms() {
        val digest = ByteArray(16)
        val patch = LegacyDelta.Patch(8, ByteArray(8))
        val delta = LegacyDelta(digest, digest, listOf(patch, patch))
        val wire = delta.encode()
        val base = ByteArray(80)
        assertFailsWith<IllegalArgumentException> { LegacyDelta.decode(wire).apply(base) { digest } }
        assertFailsWith<IllegalArgumentException> { LegacyDelta.decode(wire.copyOf().apply { this[48] = 7 }) }
        assertFailsWith<IllegalArgumentException> { LegacyDelta.decode(wire.copyOf().apply { this[7] = 50 }) }
    }
}
