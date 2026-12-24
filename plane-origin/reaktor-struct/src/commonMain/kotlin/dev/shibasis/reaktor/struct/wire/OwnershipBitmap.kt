package dev.shibasis.reaktor.struct.wire

internal class OwnershipBitmap(private val imageBytes: Long) {
    init {
        require(imageBytes in 0..Int.MAX_VALUE.toLong())
    }

    private val units = ((imageBytes + 7L) ushr 3).toInt()
    private val words = LongArray((units + 63) ushr 6)

    fun claim(off: Long, size: Long): Boolean {
        if (off !in 0..imageBytes || size !in 0..imageBytes - off) return false
        if (size == 0L) return true
        val u0 = (off ushr 3).toInt()
        val uEnd = ((off + size + 7L) ushr 3).toInt()
        if (u0 >= uEnd) return true
        if (uEnd > units) return false

        val w0 = u0 ushr 6
        val b0 = u0 and 63
        val uLast = uEnd - 1
        val w1 = uLast ushr 6
        val b1 = uLast and 63

        val headMask = -1L shl b0
        val tailMask = -1L ushr (63 - b1)

        if (w0 == w1) {
            val mask = headMask and tailMask
            val cur = words[w0]
            if ((cur and mask) != 0L) return false
            words[w0] = cur or mask
            return true
        }

        if ((words[w0] and headMask) != 0L) return false
        var w = w0 + 1
        while (w < w1) {
            if (words[w] != 0L) return false
            w++
        }
        if ((words[w1] and tailMask) != 0L) return false

        words[w0] = words[w0] or headMask
        w = w0 + 1
        while (w < w1) {
            words[w] = -1L
            w++
        }
        words[w1] = words[w1] or tailMask
        return true
    }
}
