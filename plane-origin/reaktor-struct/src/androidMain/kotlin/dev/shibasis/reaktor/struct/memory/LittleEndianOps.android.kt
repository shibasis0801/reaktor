package dev.shibasis.reaktor.struct.memory

/**
 * Android API 26+ little-endian accessors (ART compiles shift-OR byte loads into single LDR/STR on ARM64).
 */
actual object LittleEndianOps {
    actual fun getU16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    actual fun getI32(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    actual fun getU32(buf: ByteArray, off: Int): Long = getI32(buf, off).toLong() and 0xFFFFFFFFL

    actual fun getI64(buf: ByteArray, off: Int): Long {
        val lo = getI32(buf, off).toLong() and 0xFFFFFFFFL
        val hi = getI32(buf, off + 4).toLong()
        return lo or (hi shl 32)
    }

    actual fun getF32(buf: ByteArray, off: Int): Float = Float.fromBits(getI32(buf, off))
    actual fun getF64(buf: ByteArray, off: Int): Double = Double.fromBits(getI64(buf, off))

    actual fun putU16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    actual fun putI32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    actual fun putI64(buf: ByteArray, off: Int, v: Long) {
        putI32(buf, off, v.toInt())
        putI32(buf, off + 4, (v ushr 32).toInt())
    }

    actual fun putF32(buf: ByteArray, off: Int, v: Float) {
        putI32(buf, off, v.toRawBits())
    }
    actual fun putF64(buf: ByteArray, off: Int, v: Double) {
        putI64(buf, off, v.toRawBits())
    }

    actual fun eqStr16(buf: ByteArray, off: Int, k0: Long, k1: Long): Boolean =
        getI64(buf, off) == k0 && getI64(buf, off + 8) == k1
}
