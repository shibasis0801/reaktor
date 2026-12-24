package dev.shibasis.reaktor.struct.crypto

import dev.shibasis.reaktor.struct.memory.LittleEndianOps

object Utf8Validator {
    private const val HIGH_BITS_MASK: Long = -0x7f7f7f7f7f7f7f80L // 0x8080808080808080

    /** Returns -1 if valid RFC 3629 UTF-8, or exact relative bad byte index (>= 0) on violation. */
    fun findInvalidOffset(data: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return -1
        var index = skipAsciiWords(data, off, len, 0)
        while (index < len) {
            val lead = data[off + index].toInt() and 0xFF
            if (lead < 0x80) {
                index = skipAsciiWords(data, off, len, index + 1)
            } else {
                val width = sequenceWidth(lead)
                if (width == 0 || width > len - index || !validSequence(data, off + index, lead, width)) return index
                index += width
            }
        }
        return -1
    }

    private fun skipAsciiWords(data: ByteArray, off: Int, len: Int, start: Int): Int {
        var index = start
        while (index <= len - 8 && (LittleEndianOps.getI64(data, off + index) and HIGH_BITS_MASK) == 0L) {
            index += 8
        }
        return index
    }

    private fun sequenceWidth(lead: Int): Int = when (lead) {
        in 0xC2..0xDF -> 2
        in 0xE0..0xEF -> 3
        in 0xF0..0xF4 -> 4
        else -> 0
    }

    private fun validSequence(data: ByteArray, off: Int, lead: Int, width: Int): Boolean {
        val second = data[off + 1].toInt() and 0xFF
        val validSecond = when (lead) {
            0xE0 -> second in 0xA0..0xBF
            0xED -> second in 0x80..0x9F
            0xF0 -> second in 0x90..0xBF
            0xF4 -> second in 0x80..0x8F
            else -> second in 0x80..0xBF
        }
        if (!validSecond) return false
        for (at in 2 until width) {
            if ((data[off + at].toInt() and 0xC0) != 0x80) return false
        }
        return true
    }
}
