package dev.shibasis.reaktor.struct.memory

/**
 * Platform-specialized little-endian direct memory accessors:
 * - JVM: `VarHandle` + JDK 22+/25 FFM `MemorySegment`
 * - Android: API-26+ safe little-endian byte loads/stores
 * - iOS/Apple Native: LLVM-intrinsic `ByteArray.getLongAt`/`getIntAt`
 * - JS: 32-bit-half Int ops avoiding boxed `Long`
 */
expect object LittleEndianOps {
    fun getU16(buf: ByteArray, off: Int): Int
    fun getI32(buf: ByteArray, off: Int): Int
    fun getU32(buf: ByteArray, off: Int): Long
    fun getI64(buf: ByteArray, off: Int): Long
    fun getF32(buf: ByteArray, off: Int): Float
    fun getF64(buf: ByteArray, off: Int): Double

    fun putU16(buf: ByteArray, off: Int, v: Int)
    fun putI32(buf: ByteArray, off: Int, v: Int)
    fun putI64(buf: ByteArray, off: Int, v: Long)
    fun putF32(buf: ByteArray, off: Int, v: Float)
    fun putF64(buf: ByteArray, off: Int, v: Double)

    fun eqStr16(buf: ByteArray, off: Int, k0: Long, k1: Long): Boolean
}
