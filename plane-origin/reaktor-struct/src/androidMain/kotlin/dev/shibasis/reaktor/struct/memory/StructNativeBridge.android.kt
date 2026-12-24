@file:Suppress("KotlinJniMissingFunction")

package dev.shibasis.reaktor.struct.memory

import java.nio.ByteBuffer

/** Normal JNI keeps buffers reachable and permits full verification to allocate and reach safepoints. */
internal object StructNativeBridge {
    const val DIRECT_OFFLOAD_THRESHOLD: Int = 8
    const val ARRAY_OFFLOAD_THRESHOLD: Int = 256
    const val BULK_OFFLOAD_THRESHOLD: Int = DIRECT_OFFLOAD_THRESHOLD

    val isAvailable: Boolean = runCatching {
        System.loadLibrary("ReaktorStruct")
        true
    }.getOrDefault(false)

    @JvmStatic
    external fun rsVerifyBytesDirect(buffer: ByteBuffer): Int

    @JvmStatic
    external fun rsSumF64I32StridedDirect(
        buffer: ByteBuffer,
        baseOff: Int,
        count: Int,
        stride: Int,
        f64Off: Int,
        i32Off: Int,
    ): Double

    @JvmStatic
    external fun rsCountFilterU8I32Direct(
        buffer: ByteBuffer,
        baseOff: Int,
        count: Int,
        stride: Int,
        u8Off: Int,
        i32Off: Int,
        gtThreshold: Int,
    ): Long

    @JvmStatic
    external fun rsCountStr16EqDirect(
        buffer: ByteBuffer,
        baseOff: Int,
        count: Int,
        stride: Int,
        strOff: Int,
        k0: Long,
        k1: Long,
    ): Long

    @JvmStatic
    external fun rsVerifyBytesArray(array: ByteArray, off: Int, len: Int): Int

    @JvmStatic
    external fun rsVerifyUtf8Array(array: ByteArray, off: Int, len: Int): Int

    @JvmStatic
    external fun rsCountStr16EqArray(
        array: ByteArray,
        baseOff: Int,
        count: Int,
        stride: Int,
        strOff: Int,
        k0: Long,
        k1: Long,
    ): Long

    @JvmStatic
    external fun rsCountFilterU8I32Array(
        array: ByteArray,
        baseOff: Int,
        count: Int,
        stride: Int,
        u8Off: Int,
        i32Off: Int,
        gtThreshold: Int,
    ): Long
}
