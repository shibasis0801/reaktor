package dev.shibasis.reaktor.remote.delta

import dev.shibasis.reaktor.remote.protocol.WireBytes

/** RSDLTA01 for peers that use the original fixed-size, word-aligned wire format. */
class LegacyDelta(
    val baseDigest: ByteArray,
    val resultDigest: ByteArray,
    val patches: List<Patch>,
) {
    data class Patch(val offsetUnits: Int, val bytes: ByteArray)

    fun encode(): ByteArray {
        require(baseDigest.size == DIGEST_BYTES && resultDigest.size == DIGEST_BYTES)
        val length = HEADER_BYTES + patches.sumOf { ENTRY_BYTES + it.bytes.size.toLong() }
        require(length <= Int.MAX_VALUE)
        val wire = ByteArray(length.toInt())
        magic.copyInto(wire)
        baseDigest.copyInto(wire, 8)
        resultDigest.copyInto(wire, 24)
        WireBytes.put32(wire, 40, patches.size)
        var cursor = HEADER_BYTES
        for (patch in patches) {
            require(patch.bytes.size <= 65535)
            WireBytes.put32(wire, cursor, patch.offsetUnits)
            WireBytes.put16(wire, cursor + 4, patch.bytes.size)
            patch.bytes.copyInto(wire, cursor + ENTRY_BYTES)
            cursor += ENTRY_BYTES + patch.bytes.size
        }
        return wire
    }

    fun apply(image: ByteArray, digest: (ByteArray) -> ByteArray): ByteArray {
        require(image.size >= IMAGE_HEADER_BYTES)
        if (!digest(image).contentEquals(baseDigest)) throw DeltaDigestMismatch("Delta base digest mismatch")
        var next = IMAGE_HEADER_BYTES.toLong()
        for (patch in patches) {
            val offset = patch.offsetUnits.toUInt().toLong() * 8
            require(patch.bytes.isNotEmpty() && patch.bytes.size % 8 == 0)
            require(offset >= next && offset <= image.size.toLong() - patch.bytes.size)
            next = offset + patch.bytes.size
        }
        val candidate = image.copyOf()
        for (patch in patches) patch.bytes.copyInto(candidate, (patch.offsetUnits.toLong() * 8).toInt())
        val after = digest(candidate)
        if (!after.contentEquals(resultDigest)) throw DeltaDigestMismatch("Delta result digest mismatch")
        if (WireBytes.i32(candidate, 12) and 1 != 0) after.copyInto(candidate, DIGEST_OFFSET)
        return candidate
    }

    companion object {
        private val magic = "RSDLTA01".encodeToByteArray()
        private const val DIGEST_BYTES = 16
        private const val DIGEST_OFFSET = 48
        private const val IMAGE_HEADER_BYTES = 64
        private const val HEADER_BYTES = 44
        private const val ENTRY_BYTES = 6
        private const val MAX_PATCH_BYTES = 65520

        fun decode(wire: ByteArray): LegacyDelta {
            require(wire.size >= HEADER_BYTES && magic.indices.all { wire[it] == magic[it] })
            val count = WireBytes.u32(wire, 40)
            require(count <= (wire.size - HEADER_BYTES) / ENTRY_BYTES)
            val patches = ArrayList<Patch>(count.toInt())
            var cursor = HEADER_BYTES
            repeat(count.toInt()) {
                require(cursor <= wire.size - ENTRY_BYTES)
                val offset = WireBytes.i32(wire, cursor)
                val length = WireBytes.u16(wire, cursor + 4)
                cursor += ENTRY_BYTES
                require(length > 0 && length % 8 == 0 && length <= wire.size - cursor)
                patches.add(Patch(offset, wire.copyOfRange(cursor, cursor + length)))
                cursor += length
            }
            require(cursor == wire.size)
            return LegacyDelta(wire.copyOfRange(8, 24), wire.copyOfRange(24, 40), patches)
        }

        fun diff(base: ByteArray, result: ByteArray, digest: (ByteArray) -> ByteArray): LegacyDelta? {
            if (base.size != result.size || base.size < IMAGE_HEADER_BYTES || base.size % 8 != 0) return null
            if ((0 until DIGEST_OFFSET).any { base[it] != result[it] }) return null
            val patches = ArrayList<Patch>()
            var cursor = IMAGE_HEADER_BYTES
            var length = HEADER_BYTES.toLong()
            while (cursor < result.size) {
                if (sameWord(base, result, cursor)) {
                    cursor += 8
                    continue
                }
                val start = cursor
                while (cursor < result.size && cursor - start < MAX_PATCH_BYTES && !sameWord(base, result, cursor)) {
                    cursor += 8
                }
                length += ENTRY_BYTES + cursor - start
                if (length >= result.size) return null
                patches.add(Patch(start / 8, result.copyOfRange(start, cursor)))
            }
            return LegacyDelta(digest(base), digest(result), patches)
        }

        private fun sameWord(base: ByteArray, result: ByteArray, offset: Int): Boolean =
            WireBytes.i64(base, offset) == WireBytes.i64(result, offset)
    }
}
