package dev.shibasis.reaktor.struct.memory

import android.os.Build
import android.os.SharedMemory
import dev.shibasis.reaktor.struct.schema.RsError
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import dev.shibasis.reaktor.struct.wire.BlockVerifier

private const val SCRATCH_CAPACITY = 4096

private val DIRECT_STR_SCRATCH: ThreadLocal<ByteArray> = ThreadLocal.withInitial {
    ByteArray(SCRATCH_CAPACITY)
}

private val DIRECT_SHA256: ThreadLocal<MessageDigest> = ThreadLocal.withInitial {
    MessageDigest.getInstance("SHA-256")
}

/** The monitor pins both the Java buffer and the mapping through each complete JNI call. */
class DirectBlockView(source: ByteBuffer) {
    private var storage: ByteBuffer? = source.slice().order(ByteOrder.LITTLE_ENDIAN)
    private val buffer get() = checkNotNull(storage) { "Block is closed" }
    private val range = BlockRange(source.remaining().toLong())
    private val native get() = buffer.isDirect && StructNativeBridge.isAvailable

    internal fun invalidate(cleanup: () -> Unit) = synchronized(this) {
        if (storage != null) {
            storage = null
            cleanup()
        }
    }

    internal val closed get() = synchronized(this) { storage == null }

    @Synchronized
    fun byteSize(): Int = buffer.capacity()

    @Synchronized
    fun getBool(off: Int): Boolean = buffer.get(off).toInt() != 0
    @Synchronized
    fun getI8(off: Int): Byte = buffer.get(off)
    @Synchronized
    fun getU8(off: Int): Int = buffer.get(off).toInt() and 0xFF
    @Synchronized
    fun getI16(off: Int): Short = buffer.getShort(off)
    @Synchronized
    fun getU16(off: Int): Int = buffer.getShort(off).toInt() and 0xFFFF
    @Synchronized
    fun getI32(off: Int): Int = buffer.getInt(off)
    @Synchronized
    fun getU32(off: Int): Long = buffer.getInt(off).toLong() and 0xFFFFFFFFL
    @Synchronized
    fun getI64(off: Int): Long = buffer.getLong(off)
    @Synchronized
    fun getF32(off: Int): Float = buffer.getFloat(off)
    @Synchronized
    fun getF64(off: Int): Double = buffer.getDouble(off)

    @Synchronized
    fun setBool(off: Int, v: Boolean) {
        buffer.put(off, if (v) 1.toByte() else 0.toByte())
    }

    @Synchronized
    fun setI8(off: Int, v: Byte) {
        buffer.put(off, v)
    }

    @Synchronized
    fun setI16(off: Int, v: Short) {
        buffer.putShort(off, v)
    }

    @Synchronized
    fun setU16(off: Int, v: Int) {
        buffer.putShort(off, v.toShort())
    }

    @Synchronized
    fun setI32(off: Int, v: Int) {
        buffer.putInt(off, v)
    }

    @Synchronized
    fun setI64(off: Int, v: Long) {
        buffer.putLong(off, v)
    }

    @Synchronized
    fun setF32(off: Int, v: Float) {
        buffer.putFloat(off, v)
    }

    @Synchronized
    fun setF64(off: Int, v: Double) {
        buffer.putDouble(off, v)
    }

    @Synchronized
    fun eqStr16(off: Int, k0: Long, k1: Long): Boolean =
        buffer.getLong(off) == k0 && buffer.getLong(off + 8) == k1

    @Synchronized
    fun str16Length(slotOff: Int): Int {
        range.check(slotOff.toLong(), 16)
        return buffer.getInt(slotOff).also { require(it >= 0) }
    }

    @Synchronized
    fun str16DataOffset(slotOff: Int): Int {
        val len = str16Length(slotOff)
        val offset = if (len <= StructSpec.STR_INLINE_MAX) slotOff + 4L else range.reference(getU32(slotOff + 12))
        return range.check(offset, len.toLong()).toInt()
    }

    @Synchronized
    fun readBytes(off: Int, len: Int): ByteArray {
        range.check(off.toLong(), len.toLong())
        val view = buffer.duplicate()
        if (len == 0) return EMPTY_BYTES
        val out = ByteArray(len)
        view.position(off)
        view.get(out, 0, len)
        return out
    }

    @Synchronized
    fun readStr16(slotOff: Int): String {
        val len = str16Length(slotOff)
        if (len == 0) return ""
        val srcOff = str16DataOffset(slotOff)
        val view = buffer.duplicate()
        view.position(srcOff)
        if (len <= SCRATCH_CAPACITY) {
            val scratch = DIRECT_STR_SCRATCH.get()!!
            view.get(scratch, 0, len)
            return scratch.decodeToString(0, len, throwOnInvalidSequence = true)
        }
        val out = ByteArray(len)
        view.get(out, 0, len)
        return out.decodeToString(throwOnInvalidSequence = true)
    }

    @Synchronized
    fun eqStr16Utf8(slotOff: Int, utf8: ByteArray, prefix8Le: Long = packPrefix8Le(utf8)): Boolean {
        val len = str16Length(slotOff)
        if (len != utf8.size) return false
        if (len == 0) return true
        if (buffer.getLong(slotOff + 4) != prefix8Le) return false
        if (len <= 8) return true
        val base = str16DataOffset(slotOff)
        for (i in 8 until len) {
            if (buffer.get(base + i) != utf8[i]) return false
        }
        return true
    }

    @Synchronized
    fun compareStr16Utf8(slotOff: Int, utf8: ByteArray, prefix8Be: Long = packPrefix8Be(utf8)): Int {
        str16Length(slotOff)
        val slotPrefixBe = java.lang.Long.reverseBytes(buffer.getLong(slotOff + 4))
        if (slotPrefixBe != prefix8Be) return java.lang.Long.compareUnsigned(slotPrefixBe, prefix8Be)
        val len = str16Length(slotOff)
        val minLen = minOf(len, utf8.size)
        if (minLen <= 8) return len - utf8.size
        val base = str16DataOffset(slotOff)
        for (i in 8 until minLen) {
            val a = buffer.get(base + i).toInt() and 0xFF
            val b = utf8[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return len - utf8.size
    }

    /**
     * Counts rows where a `Str16` column matches `[k0, k1]`, automatically routing bulk scans
     * (`count >= DIRECT_OFFLOAD_THRESHOLD`) on direct buffers through `JNI` NEON SIMD.
     */
    @Synchronized
    fun countStr16Eq(rowsOff: Int, count: Int, stride: Int, strOff: Int, k0: Long, k1: Long): Long {
        check(!closed)
        range.rows(rowsOff.toLong(), count, stride, strOff, 16)
        if (count >= StructNativeBridge.DIRECT_OFFLOAD_THRESHOLD && native) {
            return StructNativeBridge.rsCountStr16EqDirect(
                buffer, rowsOff,
                count,
                stride,
                strOff,
                k0,
                k1,
            )
        }
        var matches = 0L
        var off = rowsOff + strOff
        for (i in 0 until count) {
            if (buffer.getLong(off) == k0 && buffer.getLong(off + 8) == k1) matches++
            off += stride
        }
        return matches
    }

    /**
     * Counts rows where `u8 != 0 && i32 > gtThreshold`, routing bulk direct scans to `JNI` NEON.
     */
    @Synchronized
    fun countFilterU8I32(
        rowsOff: Int,
        count: Int,
        stride: Int,
        u8Off: Int,
        i32Off: Int,
        gtThreshold: Int,
    ): Long {
        check(!closed)
        range.rows(rowsOff.toLong(), count, stride, u8Off, 1)
        range.rows(rowsOff.toLong(), count, stride, i32Off, 4)
        if (count >= StructNativeBridge.DIRECT_OFFLOAD_THRESHOLD && native) {
            return StructNativeBridge.rsCountFilterU8I32Direct(
                buffer, rowsOff,
                count,
                stride,
                u8Off,
                i32Off,
                gtThreshold,
            )
        }
        var matches = 0L
        var row = rowsOff
        for (i in 0 until count) {
            if (buffer.get(row + u8Off).toInt() != 0 && buffer.getInt(row + i32Off) > gtThreshold) {
                matches++
            }
            row += stride
        }
        return matches
    }

    /**
     * Sums `f64 + i32` across strided rows, routing bulk direct scans to `JNI`.
     */
    @Synchronized
    fun sumF64I32Strided(rowsOff: Int, count: Int, stride: Int, f64Off: Int, i32Off: Int): Double {
        check(!closed)
        range.rows(rowsOff.toLong(), count, stride, f64Off, 8)
        range.rows(rowsOff.toLong(), count, stride, i32Off, 4)
        if (count >= StructNativeBridge.DIRECT_OFFLOAD_THRESHOLD && native) {
            return StructNativeBridge.rsSumF64I32StridedDirect(
                buffer, rowsOff,
                count,
                stride,
                f64Off,
                i32Off,
            )
        }
        var acc = 0.0
        var row = rowsOff
        for (i in 0 until count) {
            acc += buffer.getDouble(row + f64Off) + buffer.getInt(row + i32Off).toDouble()
            row += stride
        }
        return acc
    }

    @Synchronized
    fun features(): Int = buffer.getInt(StructSpec.HDR_OFF_FEATURES)
    @Synchronized
    fun imageLength(): Long = buffer.getLong(StructSpec.HDR_OFF_IMAGE_LENGTH)
    @Synchronized
    fun shapeCount(): Int = buffer.getInt(StructSpec.HDR_OFF_SHAPE_COUNT)
    @Synchronized
    fun rootKind(): SlotKind? = SlotKind.fromCode(getU8(StructSpec.HDR_OFF_ROOT_ANY))
    @Synchronized
    fun rootElemKind(): SlotKind? = SlotKind.fromCode(getU8(StructSpec.HDR_OFF_ROOT_ANY + 1))
    @Synchronized
    fun rootShapeId(): Int = getU16(StructSpec.HDR_OFF_ROOT_ANY + 2)
    @Synchronized
    fun rootRef(): Long = getU32(StructSpec.HDR_OFF_ROOT_ANY + 8)
    @Synchronized
    fun arrayElem0(arrayRef: Long): Int {
        check(!closed)
        return range.array(arrayRef).toInt()
    }
    @Synchronized
    fun arrayLength(arrayRef: Long): Int {
        val start = arrayElem0(arrayRef)
        val length = getU32(start - 8)
        val capacity = getU32(start - 4)
        require(length <= capacity && capacity <= range.size - start)
        return length.toInt()
    }

    /**
     * Zero-copy Rev 4 128-bit SHA-256 digest via Android's Conscrypt/BoringSSL `MessageDigest.update(ByteBuffer)`.
     */
    @Synchronized
    fun computeBlockDigest128(len: Int = imageLength().also { range.check(0, it) }.toInt()): ByteArray {
        check(!closed)
        range.check(0, len.toLong())
        val md = DIRECT_SHA256.get()!!.apply { reset() }
        if (len >= StructSpec.HDR_SIZE_BYTES) {
            md.update(sliceRange(0, StructSpec.HDR_OFF_DIGEST))
            md.update(ZERO_16, 0, 16)
            if (len > StructSpec.HDR_SIZE_BYTES) {
                md.update(sliceRange(StructSpec.HDR_SIZE_BYTES, len))
            }
        } else if (len > 0) {
            md.update(sliceRange(0, len))
        }
        return md.digest().copyOfRange(0, 16)
    }

    /**
     * Verifies the 64-byte Rev 4 block header and optional canonical SHA-256 digest in place.
     */
    @Synchronized
    fun verifyHeaderAndDigest(
        limits: RsLimits = RsLimits(),
        verifyDigest: Boolean = true,
    ): RsError {
        verifyHeaderPrefix().let { if (!it.ok) return it }
        val imgLen = imageLength()
        verifyHeaderLengths(imgLen, limits).let { if (!it.ok) return it }
        return verifyHeaderDigest(features(), imgLen, verifyDigest)
    }

    private fun verifyHeaderPrefix(): RsError {
        if (buffer.capacity().toLong() < StructSpec.HDR_SIZE_BYTES.toLong()) {
            return RsError(RsStatus.ERR_BAD_LENGTH, 0L, message = "Buffer shorter than 64-byte header")
        }
        if (buffer.getLong(0) != MAGIC_LE_LONG) {
            return RsError(RsStatus.ERR_BAD_MAGIC, 0L, message = "Magic is not RKSTRUCT")
        }
        if (getU16(StructSpec.HDR_OFF_MAJOR) != StructSpec.MAJOR_VERSION) {
            return RsError(RsStatus.ERR_UNSUPPORTED_VERSION, StructSpec.HDR_OFF_MAJOR.toLong())
        }
        if (getU16(StructSpec.HDR_OFF_MINOR) != StructSpec.MINOR_VERSION) {
            return RsError(RsStatus.ERR_UNSUPPORTED_VERSION, StructSpec.HDR_OFF_MINOR.toLong())
        }
        if ((features() and StructSpec.FEAT_KNOWN_MASK.inv()) != 0) {
            return RsError(RsStatus.ERR_UNKNOWN_FEATURE, StructSpec.HDR_OFF_FEATURES.toLong())
        }
        return RsError.OK
    }

    private fun verifyHeaderLengths(imgLen: Long, limits: RsLimits): RsError {
        val maxAllowed = minOf(buffer.capacity().toLong(), limits.maxBytes, StructSpec.MAX_IMAGE_BYTES)
        val outOfBounds = imgLen < StructSpec.HDR_SIZE_BYTES.toLong() || imgLen > maxAllowed
        if (outOfBounds || (imgLen and 7L) != 0L) {
            return RsError(RsStatus.ERR_BAD_LENGTH, StructSpec.HDR_OFF_IMAGE_LENGTH.toLong())
        }
        val sc = shapeCount()
        if (sc < 0 || sc > minOf(limits.maxShapes, StructSpec.MAX_SHAPES)) {
            return RsError(RsStatus.ERR_BAD_SHAPE_TABLE, StructSpec.HDR_OFF_SHAPE_COUNT.toLong())
        }
        return RsError.OK
    }

    private fun verifyHeaderDigest(feat: Int, imgLen: Long, verifyDigest: Boolean): RsError {
        val digestOff = StructSpec.HDR_OFF_DIGEST
        if ((feat and StructSpec.FEAT_CANONICAL_DIGEST) == 0) {
            if (buffer.getLong(digestOff) != 0L || buffer.getLong(digestOff + 8) != 0L) {
                return RsError(RsStatus.ERR_NONZERO_RESERVED, digestOff.toLong())
            }
            if (verifyDigest) return RsError(RsStatus.ERR_DIGEST_MISMATCH, digestOff.toLong())
            return RsError.OK
        }
        if (!verifyDigest) return RsError.OK
        val expected = computeBlockDigest128(imgLen.toInt())
        val matchLo = buffer.getLong(digestOff) == LittleEndianOps.getI64(expected, 0)
        val matchHi = buffer.getLong(digestOff + 8) == LittleEndianOps.getI64(expected, 8)
        if (!matchLo || !matchHi) {
            return RsError(RsStatus.ERR_DIGEST_MISMATCH, digestOff.toLong())
        }
        return RsError.OK
    }

    /**
     * Runs full native C++ V1-V14 verification when this view is backed by a direct buffer and
     * `libReaktorStruct.so` is loaded; returns `RsStatus.OK` (0) on success.
     */
    @Synchronized
    fun verifyNativeFull(): Int {
        if (native) return StructNativeBridge.rsVerifyBytesDirect(buffer)
        return BlockVerifier.verifyOwned(readBytes(0, byteSize()), RsLimits(), false).code.code
    }

    private fun sliceRange(start: Int, end: Int): ByteBuffer {
        val dup = buffer.duplicate()
        dup.position(start)
        dup.limit(end)
        return dup.slice().order(ByteOrder.LITTLE_ENDIAN)
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val ZERO_16 = ByteArray(16)
        private val MAGIC_LE_LONG: Long = LittleEndianOps.getI64(StructSpec.MAGIC_BYTES, 0)

        fun packPrefix8Le(utf8: ByteArray): Long {
            val len = utf8.size
            if (len >= 8) return LittleEndianOps.getI64(utf8, 0)
            var v = 0L
            for (i in 0 until len) {
                v = v or ((utf8[i].toLong() and 0xFFL) shl (i * 8))
            }
            return v
        }

        fun packPrefix8Be(utf8: ByteArray): Long = java.lang.Long.reverseBytes(packPrefix8Le(utf8))

        fun allocateDirect(bytes: ByteArray): DirectBlockView {
            val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(bytes)
            buf.flip()
            return DirectBlockView(buf)
        }
    }
}

/**
 * Deterministically-owned Android off-heap Rev 4 block backed by either a `MappedByteBuffer` file
 * mapping or an Android API 27+ `android.os.SharedMemory` (ashmem/memfd) cross-process region.
 */
class AndroidMappedBlock private constructor(
    val view: DirectBlockView,
    private val cleanup: () -> Unit,
) : AutoCloseable {

    val byteSize: Int get() = view.byteSize()
    val isClosed: Boolean get() = view.closed

    override fun close() = view.invalidate(cleanup)

    companion object {
        private fun DirectBlockView.verifyMapped(limits: RsLimits, verifyDigest: Boolean): RsError {
            val prefix = verifyHeaderAndDigest(limits, verifyDigest)
            if (!prefix.ok) return prefix
            if (imageLength() != byteSize().toLong()) return RsError(RsStatus.ERR_BAD_LENGTH, 0)
            val owned = readBytes(0, byteSize())
            return BlockVerifier.verifyOwned(owned, limits, verifyDigest)
        }

        fun openReadOnly(
            file: File,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): AndroidMappedBlock {
            val raf = RandomAccessFile(file, "r")
            var owned = false
            try {
                val size = raf.length()
                require(size >= StructSpec.HDR_SIZE_BYTES.toLong() && size <= minOf(limits.maxBytes, Int.MAX_VALUE.toLong())) {
                    "AndroidMappedBlock invalid file size $size for ${file.path}"
                }
                val mapped: MappedByteBuffer = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0L, size)
                val view = DirectBlockView(mapped)
                val err = view.verifyMapped(limits, verifyDigest)
                require(err.ok) {
                    "AndroidMappedBlock verification failed for ${file.path}: ${err.code} at ${err.byteOffset}"
                }
                owned = true
                return AndroidMappedBlock(view) { raf.close() }
            } finally {
                if (!owned) runCatching { raf.close() }
            }
        }

        /**
         * Maps an Android API 27+ [SharedMemory] ashmem/memfd region as a zero-copy Rev 4 block.
         * Unmaps the buffer cleanly on [close]; does not close the caller's [SharedMemory] handle
         * unless [closeSharedMemory] is true.
         */
        @Suppress("NewApi")
        fun fromSharedMemory(
            sharedMemory: SharedMemory,
            readOnly: Boolean = true,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
            closeSharedMemory: Boolean = false,
        ): AndroidMappedBlock {
            check(Build.VERSION.SDK_INT >= 27) { "android.os.SharedMemory requires Android API 27+" }
            val mapped = try {
                if (readOnly) sharedMemory.mapReadOnly() else sharedMemory.mapReadWrite()
            } catch (failure: Throwable) {
                if (closeSharedMemory) sharedMemory.close()
                throw failure
            }
            var owned = false
            try {
                val view = DirectBlockView(mapped)
                val err = view.verifyMapped(limits, verifyDigest)
                require(err.ok) {
                    "SharedMemory block verification failed: ${err.code} at ${err.byteOffset}"
                }
                owned = true
                return AndroidMappedBlock(view) {
                    try {
                        SharedMemory.unmap(mapped)
                    } finally {
                        if (closeSharedMemory) sharedMemory.close()
                    }
                }
            } finally {
                if (!owned) {
                    runCatching { SharedMemory.unmap(mapped) }
                    if (closeSharedMemory) runCatching { sharedMemory.close() }
                }
            }
        }
    }
}
