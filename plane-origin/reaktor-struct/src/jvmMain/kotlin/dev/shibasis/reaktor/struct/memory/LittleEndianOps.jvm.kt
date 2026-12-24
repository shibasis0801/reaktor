package dev.shibasis.reaktor.struct.memory

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder

// Top-level @JvmField VarHandles compile to static final fields so HotSpot C2 JIT
// folds them directly into single native unaligned LDR/STR instructions without VarHandleGuards.
@JvmField
internal val VH_LE_SHORT: VarHandle =
    MethodHandles.byteArrayViewVarHandle(ShortArray::class.java, ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val VH_LE_INT: VarHandle =
    MethodHandles.byteArrayViewVarHandle(IntArray::class.java, ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val VH_LE_LONG: VarHandle =
    MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val VH_LE_FLOAT: VarHandle =
    MethodHandles.byteArrayViewVarHandle(FloatArray::class.java, ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val VH_LE_DOUBLE: VarHandle =
    MethodHandles.byteArrayViewVarHandle(DoubleArray::class.java, ByteOrder.LITTLE_ENDIAN)

actual object LittleEndianOps {
    actual fun getU16(buf: ByteArray, off: Int): Int = (VH_LE_SHORT.get(buf, off) as Short).toInt() and 0xFFFF
    actual fun getI32(buf: ByteArray, off: Int): Int = VH_LE_INT.get(buf, off) as Int
    actual fun getU32(buf: ByteArray, off: Int): Long = (VH_LE_INT.get(buf, off) as Int).toLong() and 0xFFFFFFFFL
    actual fun getI64(buf: ByteArray, off: Int): Long = VH_LE_LONG.get(buf, off) as Long
    actual fun getF32(buf: ByteArray, off: Int): Float = VH_LE_FLOAT.get(buf, off) as Float
    actual fun getF64(buf: ByteArray, off: Int): Double = VH_LE_DOUBLE.get(buf, off) as Double

    actual fun putU16(buf: ByteArray, off: Int, v: Int) {
        VH_LE_SHORT.set(buf, off, v.toShort())
    }
    actual fun putI32(buf: ByteArray, off: Int, v: Int) {
        VH_LE_INT.set(buf, off, v)
    }
    actual fun putI64(buf: ByteArray, off: Int, v: Long) {
        VH_LE_LONG.set(buf, off, v)
    }
    actual fun putF32(buf: ByteArray, off: Int, v: Float) {
        VH_LE_FLOAT.set(buf, off, v)
    }
    actual fun putF64(buf: ByteArray, off: Int, v: Double) {
        VH_LE_DOUBLE.set(buf, off, v)
    }

    actual fun eqStr16(buf: ByteArray, off: Int, k0: Long, k1: Long): Boolean =
        (VH_LE_LONG.get(buf, off) as Long) == k0 && (VH_LE_LONG.get(buf, off + 8) as Long) == k1
}
