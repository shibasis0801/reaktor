package dev.shibasis.reaktor.struct.rev41

import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.BlockTemplate
import dev.shibasis.reaktor.struct.crypto.ChunkDigest
import dev.shibasis.reaktor.struct.delta.RsDelta
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DeltaAndChunkTest {
    @Test
    fun variableSizeAppendRoundTripsWithACompactDelta() {
        val symbols = values()
        roundTrip(array(symbols), array(symbols + longArrayOf(2999, 455, 44)))
    }

    @Test
    fun variableSizeFrontInsertRoundTripsWithACompactDelta() {
        val symbols = values()
        roundTrip(array(symbols), array(longArrayOf(2999, 455, 44) + symbols))
    }

    @Test
    fun touchedChunksRehashAcrossBoundariesAndGrowth() {
        val size = ChunkDigest.CHUNK_BYTES
        val base = ByteArray(size * 3 - 7) { it.toByte() }
        val digest = ChunkDigest.decode(ChunkDigest.compute(base).encode())
        assertEquals(3, digest.chunkCount)
        val updated = base.copyOf(size * 3 + 11)
        updated[size - 1] = 13
        updated[size] = 37
        assertFalse(digest.verifyChunk(updated.copyOf(base.size), 0))
        assertTrue(digest.verifyChunk(updated.copyOf(base.size), 2))
        val incremental = digest.rehashTouched(updated, listOf((size - 1).toLong()..size.toLong()))
        assertContentEquals(ChunkDigest.compute(updated).encode(), incremental.encode())
        assertTrue(incremental.verify(updated))
        val smaller = updated.copyOf(size + 1)
        val shrunk = incremental.rehashTouched(smaller, emptyList())
        assertContentEquals(ChunkDigest.compute(smaller).encode(), shrunk.encode())
    }

    private fun roundTrip(base: ByteArray, result: ByteArray) {
        assertNotNull(BlockTemplate.admit(base, 0, Admission.REMOTE))
        assertNotNull(BlockTemplate.admit(result, 0, Admission.REMOTE))
        val encoded = assertNotNull(RsDelta.diff(base, result)).encode()
        assertContentEquals("RSDLTA02".encodeToByteArray(), encoded.copyOfRange(0, 8))
        assertTrue(encoded.size < result.size / 20)
        val (delta, decoded) = RsDelta.decode(encoded)
        assertTrue(decoded.ok)
        val (image, status) = assertNotNull(delta).apply(base)
        assertTrue(status.ok)
        assertContentEquals(result, image)
    }

    private fun values(): LongArray = LongArray(4096) { (it + 1) * -7046029254386353131L }

    private fun array(values: LongArray): ByteArray {
        val builder = BlockBuilder()
        val (offset, ref) = builder.allocArray(values.size, 8, 8)
        builder.setRootArray(SlotKind.I64, 0, ref)
        for (index in values.indices) builder.putI64(offset + index * 8, values[index])
        return builder.finish()
    }
}
