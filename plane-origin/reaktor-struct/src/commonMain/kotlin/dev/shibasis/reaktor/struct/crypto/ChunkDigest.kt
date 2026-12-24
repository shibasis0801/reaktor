package dev.shibasis.reaktor.struct.crypto

import dev.shibasis.reaktor.struct.memory.LittleEndianOps

/** CHUNK_DIGEST sidecar: independently verifiable 64 KiB SHA-256/128 leaves, bound to an exact image length. */
class ChunkDigest private constructor(
    val imageLength: Int,
    private val leaves: List<ByteArray>,
    /** Number of leaves hashed to produce this sidecar, excluding reused or decoded leaves. */
    val hashedChunkCount: Int = leaves.size,
) {
    val chunkCount: Int get() = leaves.size

    fun leaf(index: Int): ByteArray = leaves[index].copyOf()

    fun verifyChunk(image: ByteArray, index: Int): Boolean {
        require(index in leaves.indices)
        return image.size == imageLength && leaves[index].contentEquals(hashChunk(image, index))
    }

    fun verify(image: ByteArray): Boolean = image.size == imageLength && leaves.indices.all { verifyChunk(image, it) }

    /** Caller supplies every modified byte range; untouched leaves are reused without reading their chunks. */
    fun rehashTouched(image: ByteArray, ranges: List<LongRange>): ChunkDigest =
        rehash(image, ranges, null)

    internal fun rehash(image: ByteArray, ranges: List<LongRange>, base: ByteArray?): ChunkDigest {
        require(base == null || base.size == imageLength)
        val count = chunkCount(image.size)
        val touched = BooleanArray(count)
        for (range in ranges) {
            require(!range.isEmpty() && range.first >= 0 && range.last < image.size.toLong())
            for (index in (range.first / CHUNK_BYTES).toInt()..(range.last / CHUNK_BYTES).toInt()) touched[index] = true
        }
        if (image.size != imageLength && count > 0) {
            val boundary = minOf(image.size, imageLength) / CHUNK_BYTES
            if (boundary < count) touched[boundary] = true
        }
        var hashed = 0
        val updated = List(count) { index ->
            val changed = touched[index] && (base == null || !sameChunk(base, image, index))
            if (index < leaves.size && !changed) return@List leaves[index]
            hashed++
            hashChunk(image, index)
        }
        return ChunkDigest(image.size, updated, hashed)
    }

    private fun sameChunk(base: ByteArray, image: ByteArray, index: Int): Boolean {
        val start = index * CHUNK_BYTES
        val length = minOf(CHUNK_BYTES, image.size - start)
        if (length != minOf(CHUNK_BYTES, base.size - start)) return false
        return (start until start + length).all { image[it] == base[it] }
    }

    fun encode(): ByteArray {
        val bytes = ByteArray(32 + leaves.size * 16)
        MAGIC.copyInto(bytes)
        LittleEndianOps.putI32(bytes, 8, CHUNK_BYTES)
        LittleEndianOps.putI32(bytes, 12, leaves.size)
        LittleEndianOps.putI64(bytes, 16, imageLength.toLong())
        leaves.forEachIndexed { index, leaf -> leaf.copyInto(bytes, 32 + index * 16) }
        return bytes
    }

    companion object {
        const val CHUNK_BYTES = 64 * 1024
        private val MAGIC = "RSCHNK01".encodeToByteArray()

        fun compute(image: ByteArray): ChunkDigest =
            ChunkDigest(image.size, List(chunkCount(image.size)) { hashChunk(image, it) })

        fun decode(bytes: ByteArray): ChunkDigest {
            require(bytes.size >= 32 && MAGIC.indices.all { bytes[it] == MAGIC[it] })
            require(LittleEndianOps.getI32(bytes, 8) == CHUNK_BYTES && LittleEndianOps.getI64(bytes, 24) == 0L)
            val length = LittleEndianOps.getI64(bytes, 16)
            require(length in 0..Int.MAX_VALUE.toLong())
            val count = LittleEndianOps.getU32(bytes, 12)
            require(count == chunkCount(length.toInt()).toLong() && 32L + count * 16 == bytes.size.toLong())
            val leaves = List(count.toInt()) { bytes.copyOfRange(32 + it * 16, 48 + it * 16) }
            return ChunkDigest(length.toInt(), leaves, 0)
        }

        private fun chunkCount(length: Int): Int = ((length.toLong() + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()

        private fun hashChunk(image: ByteArray, index: Int): ByteArray {
            val offset = index * CHUNK_BYTES
            return Sha256.hash(image, offset, minOf(CHUNK_BYTES, image.size - offset)).copyOf(16)
        }
    }
}
