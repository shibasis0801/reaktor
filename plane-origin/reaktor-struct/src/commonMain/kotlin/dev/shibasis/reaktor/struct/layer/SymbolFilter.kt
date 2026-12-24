package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.VerifiedImage
import dev.shibasis.reaktor.struct.wire.BlockBuilder

/** Bloom filter for sorted symbol hashes, including the keys that shadow older rows. */
internal class SymbolFilter(size: Int) {
    private val bits = LongArray(filterWords(size))
    private val capacity = bits.size.toULong() * 64u

    fun write(builder: BlockBuilder, offset: Int) {
        bits.forEachIndexed { index, word -> builder.putI64(offset + index * 8, word) }
    }

    fun matches(image: VerifiedImage, column: LayerColumn): Boolean =
        column.length == bits.size && bits.indices.all { bits[it] == column.readLong(image, it) }

    fun add(symbol: ULong) {
        val hash = mix(symbol)
        set(hash)
        set(hash shr 32)
    }

    private fun set(hash: ULong) {
        val bit = (hash % capacity).toInt()
        bits[bit ushr 6] = bits[bit ushr 6] or (1L shl (bit and 63))
    }
}

/** Probe the verified words in place. Only the builder and admission need a scratch bitset. */
internal fun LayerColumn.mayContain(image: VerifiedImage, symbol: ULong): Boolean {
    val capacity = length.toULong() * 64u
    fun contains(hash: ULong): Boolean {
        val bit = (hash % capacity).toInt()
        return readLong(image, bit ushr 6) and (1L shl (bit and 63)) != 0L
    }
    val hash = mix(symbol)
    return contains(hash) && contains(hash shr 32)
}

private fun mix(symbol: ULong): ULong {
    val first = (symbol xor (symbol shr 30)) * 0xbf58476d1ce4e5b9uL
    val second = (first xor (first shr 27)) * 0x94d049bb133111ebuL
    return second xor (second shr 31)
}

internal fun filterWords(rows: Int): Int = minOf(1L shl 21, 1 + rows.toLong() / 6).toInt()
