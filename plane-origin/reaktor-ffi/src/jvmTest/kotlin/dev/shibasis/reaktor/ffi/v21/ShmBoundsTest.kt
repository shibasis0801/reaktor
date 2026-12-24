package dev.shibasis.reaktor.ffi.v21

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier2.ShmRingRegion
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

class ShmBoundsTest {
    @Test
    fun forgedRequestsAreRejectedBeforeDispatch() {
        ShmRingRegion.create("shm_bounds_${System.nanoTime()}").use { region ->
            val half = region.arenaHalfBytes.toLong()
            val bad = listOf(0xfffffff8L to 8, 1L to 8, 0L to -1, half - 8 to 9, half + 8 to 0, 0L to 8)
            for ((index, slice) in bad.withIndex()) {
                val descriptor = region.ringReqOff + 32L * index
                putInt(region, descriptor, index + 1)
                putInt(region, descriptor + 4, 5)
                putInt(region, descriptor + 8, RffiProtocol.KIND_ASK)
                putInt(region, descriptor + 12, slice.second)
                val generation = if (index == bad.lastIndex) 1L else index + 1L
                putLong(region, descriptor + 16, (generation shl 32) or slice.first)
                putLong(region, descriptor + 24, Long.MAX_VALUE)
                putLong(region, 256L, index + 1L)
                assertEquals(1, region.serveOnce(spinIters = 0) { _, _, _, _, _ -> fail("Dispatched invalid slice") })
                val status = region.seg.get(Word, region.ringRespOff + 32L * index + 4)
                assertEquals(RffiProtocol.ERR_CONTRACT_DRIFT, status)
            }
        }
    }

    @Test
    fun forgedResponseAndLoanOffsetsAreRejected() {
        ShmRingRegion.create("shm_response_${System.nanoTime()}").use { region ->
            assertFailsWith<IllegalArgumentException> { region.submitAndBorrow(9, Long.MAX_VALUE, 8) }
            assertFailsWith<IllegalArgumentException> { region.submitAndBorrow(9, 0, -1) }
            val descriptor = region.ringRespOff
            putInt(region, descriptor, 1)
            putInt(region, descriptor + 4, RffiProtocol.OK)
            putInt(region, descriptor + 8, RffiProtocol.KIND_ANSWER)
            putInt(region, descriptor + 12, 8)
            putLong(region, descriptor + 16, (1L shl 32) or region.arenaHalfBytes.toLong())
            putLong(region, descriptor + 24, Long.MAX_VALUE)
            putLong(region, 512L, 1L)
            val response = ByteArray(8)
            assertEquals(
                -RffiProtocol.ERR_CONTRACT_DRIFT,
                region.callRaw(9, ByteArray(0), 0, 0, response, 0, response.size, spinIters = 0),
            )
        }
    }

    private fun putInt(region: ShmRingRegion, offset: Long, value: Int) = region.seg.set(Word, offset, value)

    private fun putLong(region: ShmRingRegion, offset: Long, value: Long) = region.seg.set(DoubleWord, offset, value)

    private companion object {
        val Word = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
        val DoubleWord = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
    }
}
