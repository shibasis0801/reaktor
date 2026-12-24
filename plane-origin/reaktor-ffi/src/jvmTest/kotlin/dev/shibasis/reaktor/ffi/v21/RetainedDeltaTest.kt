package dev.shibasis.reaktor.ffi.v21

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier3.RffiDeltaCodec
import dev.shibasis.reaktor.remote.delta.DeltaDigestMismatch
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class RetainedDeltaTest {
    @Test
    fun resultDigestFailureLeavesRetainedBytesUntouchedInBothFormats() {
        for (variable in listOf(false, true)) {
            val retained = ByteArray(4096) { (it * 37).toByte() }
            val snapshot = retained.copyOf()
            val next = retained.copyOf().also { it[128] = 43 }
            val delta = assertNotNull(RffiDeltaCodec.diffOrNull(retained, next, variable))
            val bad = delta.copyOf().also { it[24] = (it[24].toInt() xor 1).toByte() }
            assertFailsWith<DeltaDigestMismatch> { RffiDeltaCodec.applyInPlace(retained, bad) }
            assertContentEquals(snapshot, retained)
            val unchanged = assertNotNull(RffiDeltaCodec.diffOrNull(snapshot, snapshot))
            assertContentEquals(snapshot, RffiDeltaCodec.apply(retained, unchanged))
        }
    }

    @Test
    fun wrappedLegacyReferenceDoesNotPatchAnEarlierWord() {
        val retained = ByteArray(4096)
        val next = retained.copyOf().also { it[64] = 1 }
        val delta = assertNotNull(RffiDeltaCodec.diffOrNull(retained, next))
        RffiProtocol.putI32LE(delta, 44, 0x2000_0008)
        assertFailsWith<IllegalArgumentException> { RffiDeltaCodec.applyInPlace(retained, delta) }
        assertContentEquals(ByteArray(4096), retained)
    }
}
