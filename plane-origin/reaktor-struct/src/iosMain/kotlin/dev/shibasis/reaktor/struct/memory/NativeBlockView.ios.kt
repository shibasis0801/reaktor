@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.struct.memory

import dev.shibasis.reaktor.struct.native.rs_count_filter_u8_i32
import dev.shibasis.reaktor.struct.native.rs_count_str16_eq
import dev.shibasis.reaktor.struct.native.rs_sum_f64_contiguous
import dev.shibasis.reaktor.struct.native.rs_sum_f64_i32_strided
import dev.shibasis.reaktor.struct.native.rs_verify_bytes
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Foundation.NSData
import platform.Foundation.NSRecursiveLock
import platform.Foundation.create
import platform.posix.MAP_FAILED
import platform.posix.MAP_PRIVATE
import platform.posix.O_RDONLY
import platform.posix.PROT_READ
import platform.posix.close as posixClose
import platform.posix.fstat
import platform.posix.mmap
import platform.posix.munmap
import platform.posix.open as posixOpen
import platform.posix.stat

/** The view owns its cleanup. An escaped view retains the mapped bytes until the last read leaves the lock. */
class NativeBlockView internal constructor(
    private val base: CPointer<ByteVar>,
    val byteSize: Long,
    cleanup: () -> Unit,
) {
    private val range = BlockRange(byteSize)
    private val lock = NSRecursiveLock()
    private var release: (() -> Unit)? = cleanup
    private val u8Base: CPointer<UByteVar> = base.reinterpret()

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    private inline fun <T> read(block: () -> T): T = locked {
        check(release != null) { "Block is closed" }
        block()
    }

    internal val closed: Boolean get() = locked { release == null }

    internal fun close() = locked {
        val cleanup = release
        release = null
        cleanup?.invoke()
        Unit
    }

    /** Byte loads also support unaligned offsets on strict-alignment processors. */
    private fun bits(off: Long, width: Int): Long = read {
        range.check(off, width.toLong())
        var value = 0L
        for (index in 0 until width) {
            val byte = requireNotNull(base.plus(off + index)).pointed.value
            value = value or ((byte.toLong() and 255L) shl (8 * index))
        }
        value
    }

    fun getBool(off: Long): Boolean = getI8(off).toInt() != 0
    fun getI8(off: Long): Byte = bits(off, 1).toByte()
    fun getU8(off: Long): Int = bits(off, 1).toInt()
    fun getI16(off: Long): Short = bits(off, 2).toShort()
    fun getU16(off: Long): Int = bits(off, 2).toInt()
    fun getI32(off: Long): Int = bits(off, 4).toInt()
    fun getU32(off: Long): Long = bits(off, 4)
    fun getI64(off: Long): Long = bits(off, 8)
    fun getF32(off: Long): Float = Float.fromBits(getI32(off))
    fun getF64(off: Long): Double = Double.fromBits(getI64(off))

    fun eqStr16(off: Long, k0: Long, k1: Long): Boolean = read {
        range.check(off, 16)
        getI64(off) == k0 && getI64(off + 8L) == k1
    }

    fun str16Length(slotOff: Long): Int = read {
        range.check(slotOff, 16)
        getI32(slotOff).also { require(it >= 0) }
    }

    fun str16DataOffset(slotOff: Long): Long = read {
        val len = str16Length(slotOff)
        val offset = if (len <= StructSpec.STR_INLINE_MAX) slotOff + 4L else range.reference(getU32(slotOff + 12L))
        range.check(offset, len.toLong())
    }

    fun readBytes(off: Long, len: Int): ByteArray = read {
        range.check(off, len.toLong())
        if (len == 0) ByteArray(0) else requireNotNull(base.plus(off)).readBytes(len)
    }

    fun readStr16(slotOff: Long): String = read {
        readBytes(str16DataOffset(slotOff), str16Length(slotOff)).decodeToString(throwOnInvalidSequence = true)
    }

    fun features(): Int = getI32(StructSpec.HDR_OFF_FEATURES.toLong())
    fun imageLength(): Long = getI64(StructSpec.HDR_OFF_IMAGE_LENGTH.toLong())
    fun shapeCount(): Int = getI32(StructSpec.HDR_OFF_SHAPE_COUNT.toLong())
    fun rootKind(): SlotKind? = SlotKind.fromCode(getU8(StructSpec.HDR_OFF_ROOT_ANY.toLong()))
    fun rootElemKind(): SlotKind? = SlotKind.fromCode(getU8(StructSpec.HDR_OFF_ROOT_ANY.toLong() + 1L))
    fun rootShapeId(): Int = getU16(StructSpec.HDR_OFF_ROOT_ANY.toLong() + 2L)
    fun rootRef(): Long = getU32(StructSpec.HDR_OFF_ROOT_ANY.toLong() + 8L)
    fun arrayElem0(arrayRef: Long): Long = read { range.array(arrayRef) }

    fun arrayLength(arrayRef: Long): Int = read {
        val start = range.array(arrayRef)
        val length = getU32(start - 8)
        val capacity = getU32(start - 4)
        require(length <= capacity && capacity <= byteSize - start && length <= Int.MAX_VALUE)
        length.toInt()
    }

    fun verifyNativeFull(): Int = read { rs_verify_bytes(u8Base, byteSize.toULong(), null, null) }

    fun countStr16Eq(rowsOff: Long, count: Int, stride: Int, strOff: Int, k0: Long, k1: Long): Long = read {
        range.rows(rowsOff, count, stride, strOff, 16)
        rs_count_str16_eq(
            u8Base.plus(rowsOff), count.toUInt(), stride.toUInt(), strOff.toUInt(), k0.toULong(), k1.toULong(),
        ).toLong()
    }

    fun countFilterU8I32(
        rowsOff: Long,
        count: Int,
        stride: Int,
        u8Off: Int,
        i32Off: Int,
        gtThreshold: Int,
    ): Long = read {
        range.rows(rowsOff, count, stride, u8Off, 1)
        range.rows(rowsOff, count, stride, i32Off, 4)
        rs_count_filter_u8_i32(
            u8Base.plus(rowsOff), count.toUInt(), stride.toUInt(), u8Off.toUInt(), i32Off.toUInt(), gtThreshold,
        ).toLong()
    }

    fun sumF64I32Strided(rowsOff: Long, count: Int, stride: Int, f64Off: Int, i32Off: Int): Double = read {
        range.rows(rowsOff, count, stride, f64Off, 8)
        range.rows(rowsOff, count, stride, i32Off, 4)
        rs_sum_f64_i32_strided(u8Base.plus(rowsOff), count.toUInt(), stride.toUInt(), f64Off.toUInt(), i32Off.toUInt())
    }

    fun sumF64Contiguous(off: Long, count: Int): Double = read {
        range.rows(off, count, 8, 0, 8)
        require(off % 8L == 0L)
        rs_sum_f64_contiguous(requireNotNull(base.plus(off)).reinterpret<DoubleVar>(), count.toUInt())
    }

    companion object {
        fun verifyBytesNative(bytes: ByteArray): Int {
            if (bytes.isEmpty()) return RsStatus.ERR_BAD_LENGTH.code
            return bytes.usePinned { pinned ->
                rs_verify_bytes(pinned.addressOf(0).reinterpret(), bytes.size.toULong(), null, null)
            }
        }
    }
}

class IosMappedBlock private constructor(val view: NativeBlockView) : AutoCloseable {
    val byteSize: Long get() = view.byteSize
    val isClosed: Boolean get() = view.closed

    override fun close() = view.close()

    companion object {
        private fun own(view: NativeBlockView, verifyFull: Boolean): IosMappedBlock {
            try {
                if (verifyFull) require(view.verifyNativeFull() == RsStatus.OK.code) { "Invalid mapped block" }
                return IosMappedBlock(view)
            } catch (failure: Throwable) {
                view.close()
                throw failure
            }
        }

        fun openReadOnly(path: String, verifyFull: Boolean = true): IosMappedBlock {
            val fd = posixOpen(path, O_RDONLY)
            require(fd >= 0) { "Cannot open mapped block" }
            try {
                val size = memScoped {
                    val st = alloc<stat>()
                    check(fstat(fd, st.ptr) == 0) { "Cannot stat mapped block" }
                    st.st_size
                }
                require(size in StructSpec.HDR_SIZE_BYTES.toLong()..RsLimits().maxBytes)
                val mapped = mmap(null, size.toULong(), PROT_READ, MAP_PRIVATE, fd, 0L)
                require(mapped != null && mapped != MAP_FAILED) { "Cannot map block" }
                val view = try {
                    NativeBlockView(mapped.reinterpret(), size) { munmap(mapped, size.toULong()) }
                } catch (failure: Throwable) {
                    munmap(mapped, size.toULong())
                    throw failure
                }
                return own(view, verifyFull)
            } finally {
                posixClose(fd)
            }
        }

        /** Snapshot mutable subclasses so that resizing the caller's data cannot invalidate a live pointer. */
        fun fromNSData(data: NSData, verifyFull: Boolean = true): IosMappedBlock {
            val len = data.length.toLong()
            require(len in StructSpec.HDR_SIZE_BYTES.toLong()..RsLimits().maxBytes)
            val retained = NSData.create(bytes = requireNotNull(data.bytes), length = len.toULong())
            val ptr = requireNotNull(retained.bytes)
            return own(NativeBlockView(ptr.reinterpret(), len) { retained.length }, verifyFull)
        }
    }
}
