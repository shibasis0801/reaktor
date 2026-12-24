@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package dev.shibasis.reaktor.struct.memory

/**
 * Apple/Kotlin-Native LLVM-intrinsic memory accessors (`ByteArray.getLongAt`/`getIntAt`).
 */
actual object LittleEndianOps {
    actual fun getU16(buf: ByteArray, off: Int): Int = buf.getShortAt(off).toInt() and 0xFFFF
    actual fun getI32(buf: ByteArray, off: Int): Int = buf.getIntAt(off)
    actual fun getU32(buf: ByteArray, off: Int): Long = buf.getIntAt(off).toLong() and 0xFFFFFFFFL
    actual fun getI64(buf: ByteArray, off: Int): Long = buf.getLongAt(off)
    actual fun getF32(buf: ByteArray, off: Int): Float = Float.fromBits(buf.getIntAt(off))
    actual fun getF64(buf: ByteArray, off: Int): Double = Double.fromBits(buf.getLongAt(off))

    actual fun putU16(buf: ByteArray, off: Int, v: Int) {
        buf.setShortAt(off, v.toShort())
    }
    actual fun putI32(buf: ByteArray, off: Int, v: Int) {
        buf.setIntAt(off, v)
    }
    actual fun putI64(buf: ByteArray, off: Int, v: Long) {
        buf.setLongAt(off, v)
    }
    actual fun putF32(buf: ByteArray, off: Int, v: Float) {
        buf.setIntAt(off, v.toRawBits())
    }
    actual fun putF64(buf: ByteArray, off: Int, v: Double) {
        buf.setLongAt(off, v.toRawBits())
    }

    actual fun eqStr16(buf: ByteArray, off: Int, k0: Long, k1: Long): Boolean =
        buf.getLongAt(off) == k0 && buf.getLongAt(off + 8) == k1
}
