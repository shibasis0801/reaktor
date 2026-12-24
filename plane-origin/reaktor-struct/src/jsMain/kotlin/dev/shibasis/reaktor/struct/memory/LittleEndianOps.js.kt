package dev.shibasis.reaktor.struct.memory

import org.khronos.webgl.DataView
import org.khronos.webgl.Int8Array

/**
 * JS/IR little-endian accessors backed by a 1-slot cached WebGL [DataView] over Kotlin/JS's
 * underlying `Int8Array` buffer (compiled by V8 TurboFan / JSC FTL into single unaligned loads),
 * avoiding 4-8 byte shift-OR loops and IEEE-754 bit-conversion overhead.
 */
actual object LittleEndianOps {
    private var cachedBuf: ByteArray? = null
    private var cachedDv: DataView? = null

    private fun viewOf(buf: ByteArray): DataView {
        if (buf === cachedBuf) {
            cachedDv?.let { return it }
        }
        val i8 = buf.unsafeCast<Int8Array>()
        val dv = DataView(i8.buffer, i8.byteOffset, i8.byteLength)
        cachedBuf = buf
        cachedDv = dv
        return dv
    }

    actual fun getU16(buf: ByteArray, off: Int): Int = viewOf(buf).getUint16(off, true).toInt() and 0xFFFF

    actual fun getI32(buf: ByteArray, off: Int): Int = viewOf(buf).getInt32(off, true)

    actual fun getU32(buf: ByteArray, off: Int): Long =
        viewOf(buf).getInt32(off, true).toLong() and 0xFFFFFFFFL

    actual fun getI64(buf: ByteArray, off: Int): Long {
        val dv = viewOf(buf)
        val lo = dv.getInt32(off, true).toLong() and 0xFFFFFFFFL
        val hi = dv.getInt32(off + 4, true).toLong()
        return lo or (hi shl 32)
    }

    actual fun getF32(buf: ByteArray, off: Int): Float = viewOf(buf).getFloat32(off, true)

    actual fun getF64(buf: ByteArray, off: Int): Double = viewOf(buf).getFloat64(off, true)

    actual fun putU16(buf: ByteArray, off: Int, v: Int) {
        viewOf(buf).setUint16(off, v.toShort(), true)
    }

    actual fun putI32(buf: ByteArray, off: Int, v: Int) {
        viewOf(buf).setInt32(off, v, true)
    }

    actual fun putI64(buf: ByteArray, off: Int, v: Long) {
        val dv = viewOf(buf)
        dv.setInt32(off, v.toInt(), true)
        dv.setInt32(off + 4, (v ushr 32).toInt(), true)
    }

    actual fun putF32(buf: ByteArray, off: Int, v: Float) {
        viewOf(buf).setFloat32(off, v, true)
    }

    actual fun putF64(buf: ByteArray, off: Int, v: Double) {
        viewOf(buf).setFloat64(off, v, true)
    }

    actual fun eqStr16(buf: ByteArray, off: Int, k0: Long, k1: Long): Boolean {
        val dv = viewOf(buf)
        return dv.getInt32(off, true) == k0.toInt() &&
            dv.getInt32(off + 4, true) == (k0 ushr 32).toInt() &&
            dv.getInt32(off + 8, true) == k1.toInt() &&
            dv.getInt32(off + 12, true) == (k1 ushr 32).toInt()
    }
}
