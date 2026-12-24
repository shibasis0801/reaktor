package dev.shibasis.reaktor.struct.memory

import dev.shibasis.reaktor.struct.schema.RsError
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Top-level @JvmField ValueLayouts compile to static final fields so HotSpot C2 JIT
// constant-folds MemorySegment.get/set directly into native unaligned LDR/STR instructions.
@JvmField internal val FFM_BYTE: ValueLayout.OfByte = ValueLayout.JAVA_BYTE

@JvmField
internal val FFM_LE_SHORT: ValueLayout.OfShort =
    ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val FFM_LE_INT: ValueLayout.OfInt =
    ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val FFM_LE_LONG: ValueLayout.OfLong =
    ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val FFM_LE_FLOAT: ValueLayout.OfFloat =
    ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

@JvmField
internal val FFM_LE_DOUBLE: ValueLayout.OfDouble =
    ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

private const val SCRATCH_CAPACITY = 4096
private val STR_SCRATCH: ThreadLocal<ByteArray> = ThreadLocal.withInitial { ByteArray(SCRATCH_CAPACITY) }

/**
 * Zero-copy JDK 22+/25 Foreign Function & Memory (FFM) wrapper for off-heap / mmap / native blocks.
 */
// Generated JVM views call these typed accessors by name.
@Suppress("TooManyFunctions")
class FfmBlockView(val segment: MemorySegment) {

    fun byteSize(): Long = segment.byteSize()

    fun getBool(off: Long): Boolean = segment.get(FFM_BYTE, off).toInt() != 0
    fun getI8(off: Long): Byte = segment.get(FFM_BYTE, off)
    fun getU8(off: Long): Int = segment.get(FFM_BYTE, off).toInt() and 0xFF
    fun getI16(off: Long): Short = segment.get(FFM_LE_SHORT, off)
    fun getU16(off: Long): Int = segment.get(FFM_LE_SHORT, off).toInt() and 0xFFFF
    fun getI32(off: Long): Int = segment.get(FFM_LE_INT, off)
    fun getU32(off: Long): Long = segment.get(FFM_LE_INT, off).toLong() and 0xFFFFFFFFL
    fun getI64(off: Long): Long = segment.get(FFM_LE_LONG, off)
    fun getF32(off: Long): Float = segment.get(FFM_LE_FLOAT, off)
    fun getF64(off: Long): Double = segment.get(FFM_LE_DOUBLE, off)

    fun setBool(off: Long, v: Boolean) {
        segment.set(FFM_BYTE, off, if (v) 1.toByte() else 0.toByte())
    }
    fun setI8(off: Long, v: Byte) {
        segment.set(FFM_BYTE, off, v)
    }
    fun setI16(off: Long, v: Short) {
        segment.set(FFM_LE_SHORT, off, v)
    }
    fun setU16(off: Long, v: Int) {
        segment.set(FFM_LE_SHORT, off, v.toShort())
    }
    fun setI32(off: Long, v: Int) {
        segment.set(FFM_LE_INT, off, v)
    }
    fun setI64(off: Long, v: Long) {
        segment.set(FFM_LE_LONG, off, v)
    }
    fun setF32(off: Long, v: Float) {
        segment.set(FFM_LE_FLOAT, off, v)
    }
    fun setF64(off: Long, v: Double) {
        segment.set(FFM_LE_DOUBLE, off, v)
    }

    fun eqStr16(off: Long, k0: Long, k1: Long): Boolean =
        segment.get(FFM_LE_LONG, off) == k0 && segment.get(FFM_LE_LONG, off + 8L) == k1

    fun str16Length(slotOff: Long): Int = segment.get(FFM_LE_INT, slotOff)

    fun str16DataOffset(slotOff: Long): Long {
        val n = segment.get(FFM_LE_INT, slotOff)
        return if (n <=
            StructSpec.STR_INLINE_MAX
        ) {
            slotOff + 4L
        } else {
            (
                segment.get(FFM_LE_INT, slotOff + 12L).toLong() and
                    0xFFFFFFFFL
                ) *
                8L
        }
    }

    fun readBytes(off: Long, len: Int): ByteArray {
        require(len >= 0 && off >= 0 && off <= segment.byteSize() - len) { "Bytes exceed the mapped segment" }
        if (len == 0) return EMPTY_BYTES
        val out = ByteArray(len)
        MemorySegment.copy(segment, FFM_BYTE, off, out, 0, len)
        return out
    }

    fun readStr16(slotOff: Long): String {
        val n = segment.get(FFM_LE_INT, slotOff)
        if (n == 0) return ""
        require(n > 0) { "Negative string length: $n" }
        val srcOff = if (n <= StructSpec.STR_INLINE_MAX) {
            slotOff + 4L
        } else {
            (segment.get(FFM_LE_INT, slotOff + 12L).toLong() and 0xFFFFFFFFL) * 8L
        }
        require(srcOff >= 0L && srcOff <= segment.byteSize() - n) { "String exceeds the mapped segment" }
        if (n <= SCRATCH_CAPACITY) {
            val scratch = STR_SCRATCH.get()
            MemorySegment.copy(segment, FFM_BYTE, srcOff, scratch, 0, n)
            return String(scratch, 0, n, StandardCharsets.UTF_8)
        }
        val out = ByteArray(n)
        MemorySegment.copy(segment, FFM_BYTE, srcOff, out, 0, n)
        return String(out, StandardCharsets.UTF_8)
    }

    fun readBytes16(slotOff: Long): ByteArray {
        val n = segment.get(FFM_LE_INT, slotOff)
        if (n == 0) return EMPTY_BYTES
        require(n > 0) { "Negative bytes length: $n" }
        val srcOff = if (n <= StructSpec.STR_INLINE_MAX) {
            slotOff + 4L
        } else {
            (segment.get(FFM_LE_INT, slotOff + 12L).toLong() and 0xFFFFFFFFL) * 8L
        }
        return readBytes(srcOff, n)
    }

    /**
     * Zero-allocation UTF-8 equality against a Str16 slot using 64-bit SWAR prefix checks.
     */
    fun eqStr16Utf8(slotOff: Long, utf8: ByteArray): Boolean =
        eqStr16Utf8(slotOff, utf8, packPrefix8Le(utf8))

    /**
     * Pre-packed 64-bit prefix overload for tight scan loops (avoids re-packing [utf8] prefix per row).
     */
    fun eqStr16Utf8(slotOff: Long, utf8: ByteArray, prefix8Le: Long): Boolean {
        val n = segment.get(FFM_LE_INT, slotOff)
        if (n != utf8.size) return false
        if (n == 0) return true
        // Compare first 8 bytes (zero-padded when n < 8 by Rule V11) in one 64-bit register op.
        if (segment.get(FFM_LE_LONG, slotOff + 4L) != prefix8Le) return false
        if (n <= 8) return true
        if (n <= StructSpec.STR_INLINE_MAX) {
            val inlineTail = slotOff + 4L
            for (i in 8 until n) {
                if (segment.get(FFM_BYTE, inlineTail + i) != utf8[i]) return false
            }
            return true
        }
        val at = (segment.get(FFM_LE_INT, slotOff + 12L).toLong() and 0xFFFFFFFFL) * 8L
        var i = 8
        while (i + 8 <= n) {
            if (segment.get(FFM_LE_LONG, at + i) != LittleEndianOps.getI64(utf8, i)) return false
            i += 8
        }
        while (i < n) {
            if (segment.get(FFM_BYTE, at + i) != utf8[i]) return false
            i++
        }
        return true
    }

    /**
     * Zero-allocation unsigned UTF-8 lexicographical comparison between a Str16 slot and [utf8].
     */
    fun compareStr16Utf8(slotOff: Long, utf8: ByteArray): Int =
        compareStr16Utf8(slotOff, utf8, packPrefix8Be(utf8))

    /**
     * Pre-packed big-endian 64-bit prefix overload for zero-alloc binary search.
     * Resolves 95%+ of probes in 1 LDR + 1 REV + 1 unsigned CMP without touching the string heap.
     */
    fun compareStr16Utf8(slotOff: Long, utf8: ByteArray, prefix8Be: Long): Int {
        val slotPrefixBe = java.lang.Long.reverseBytes(segment.get(FFM_LE_LONG, slotOff + 4L))
        if (slotPrefixBe != prefix8Be) {
            return java.lang.Long.compareUnsigned(slotPrefixBe, prefix8Be)
        }
        val n = segment.get(FFM_LE_INT, slotOff)
        val minLen = minOf(n, utf8.size)
        if (minLen <= 8) return n - utf8.size
        if (n <= StructSpec.STR_INLINE_MAX) {
            val inlineBase = slotOff + 4L
            for (i in 8 until minLen) {
                val a = segment.get(FFM_BYTE, inlineBase + i).toInt() and 0xFF
                val b = utf8[i].toInt() and 0xFF
                if (a != b) return a - b
            }
            return n - utf8.size
        }
        val at = (segment.get(FFM_LE_INT, slotOff + 12L).toLong() and 0xFFFFFFFFL) * 8L
        var i = 8
        while (i + 8 <= minLen) {
            val sa = java.lang.Long.reverseBytes(segment.get(FFM_LE_LONG, at + i))
            val sb = java.lang.Long.reverseBytes(LittleEndianOps.getI64(utf8, i))
            if (sa != sb) return java.lang.Long.compareUnsigned(sa, sb)
            i += 8
        }
        while (i < minLen) {
            val a = segment.get(FFM_BYTE, at + i).toInt() and 0xFF
            val b = utf8[i].toInt() and 0xFF
            if (a != b) return a - b
            i++
        }
        return n - utf8.size
    }

    /**
     * Zero-allocation equality between a Str16 slot and an ASCII [String] (every char < 128).
     */
    fun eqStr16Ascii(slotOff: Long, s: String, prefix8Le: Long): Boolean {
        val n = segment.get(FFM_LE_INT, slotOff)
        if (n != s.length) return false
        if (n == 0) return true
        if (segment.get(FFM_LE_LONG, slotOff + 4L) != prefix8Le) return false
        if (n <= 8) return true
        val base = if (n <=
            StructSpec.STR_INLINE_MAX
        ) {
            slotOff + 4L
        } else {
            (
                segment.get(FFM_LE_INT, slotOff + 12L).toLong() and
                    0xFFFFFFFFL
                ) *
                8L
        }
        for (i in 8 until n) {
            if ((segment.get(FFM_BYTE, base + i).toInt() and 0xFF) != s[i].code) return false
        }
        return true
    }

    /**
     * Zero-allocation unsigned UTF-8 lexicographical comparison between a Str16 slot and an ASCII [String].
     */
    fun compareStr16Ascii(slotOff: Long, s: String, prefix8Be: Long): Int {
        val slotPrefixBe = java.lang.Long.reverseBytes(segment.get(FFM_LE_LONG, slotOff + 4L))
        if (slotPrefixBe != prefix8Be) {
            return java.lang.Long.compareUnsigned(slotPrefixBe, prefix8Be)
        }
        val n = segment.get(FFM_LE_INT, slotOff)
        val sLen = s.length
        val minLen = if (n < sLen) n else sLen
        if (minLen <= 8) return n - sLen
        val base = if (n <=
            StructSpec.STR_INLINE_MAX
        ) {
            slotOff + 4L
        } else {
            (
                segment.get(FFM_LE_INT, slotOff + 12L).toLong() and
                    0xFFFFFFFFL
                ) *
                8L
        }
        for (i in 8 until minLen) {
            val a = segment.get(FFM_BYTE, base + i).toInt() and 0xFF
            val b = s[i].code
            if (a != b) return a - b
        }
        return n - sLen
    }

    /**
     * Zero-allocation prefix check between a Str16 slot and an ASCII prefix [s].
     */
    fun startsWithStr16Ascii(slotOff: Long, s: String, prefix8Le: Long = packAsciiPrefix8Le(s)): Boolean {
        val pLen = s.length
        if (pLen == 0) return true
        val n = segment.get(FFM_LE_INT, slotOff)
        if (n < pLen) return false
        val slotPrefix = segment.get(FFM_LE_LONG, slotOff + 4L)
        if (pLen <= 8) {
            val mask = if (pLen == 8) -1L else (1L shl (pLen * 8)) - 1L
            return (slotPrefix and mask) == (prefix8Le and mask)
        }
        if (slotPrefix != prefix8Le) return false
        val base = if (n <=
            StructSpec.STR_INLINE_MAX
        ) {
            slotOff + 4L
        } else {
            (
                segment.get(FFM_LE_INT, slotOff + 12L).toLong() and
                    0xFFFFFFFFL
                ) *
                8L
        }
        for (i in 8 until pLen) {
            if ((segment.get(FFM_BYTE, base + i).toInt() and 0xFF) != s[i].code) return false
        }
        return true
    }

    /**
     * Zero-allocation prefix check between a Str16 slot and a UTF-8 byte array prefix [utf8].
     */
    fun startsWithStr16Utf8(slotOff: Long, utf8: ByteArray, prefix8Le: Long = packPrefix8Le(utf8)): Boolean {
        val pLen = utf8.size
        if (pLen == 0) return true
        val n = segment.get(FFM_LE_INT, slotOff)
        if (n < pLen) return false
        val slotPrefix = segment.get(FFM_LE_LONG, slotOff + 4L)
        if (pLen <= 8) {
            val mask = if (pLen == 8) -1L else (1L shl (pLen * 8)) - 1L
            return (slotPrefix and mask) == (prefix8Le and mask)
        }
        if (slotPrefix != prefix8Le) return false
        val base = if (n <=
            StructSpec.STR_INLINE_MAX
        ) {
            slotOff + 4L
        } else {
            (
                segment.get(FFM_LE_INT, slotOff + 12L).toLong() and
                    0xFFFFFFFFL
                ) *
                8L
        }
        var i = 8
        while (i + 8 <= pLen) {
            if (segment.get(FFM_LE_LONG, base + i) != LittleEndianOps.getI64(utf8, i)) return false
            i += 8
        }
        while (i < pLen) {
            if (segment.get(FFM_BYTE, base + i) != utf8[i]) return false
            i++
        }
        return true
    }

    fun features(): Int = segment.get(FFM_LE_INT, StructSpec.HDR_OFF_FEATURES.toLong())
    fun imageLength(): Long = segment.get(FFM_LE_LONG, StructSpec.HDR_OFF_IMAGE_LENGTH.toLong())
    fun shapeCount(): Int = segment.get(FFM_LE_INT, StructSpec.HDR_OFF_SHAPE_COUNT.toLong())
    fun rootKind(): SlotKind? = SlotKind.fromCode(getU8(StructSpec.HDR_OFF_ROOT_ANY.toLong()))
    fun rootElemKind(): SlotKind? = SlotKind.fromCode(getU8(StructSpec.HDR_OFF_ROOT_ANY.toLong() + 1L))
    fun rootShapeId(): Int = getU16(StructSpec.HDR_OFF_ROOT_ANY.toLong() + 2L)
    fun rootRef(): Long = getU32(StructSpec.HDR_OFF_ROOT_ANY.toLong() + 8L)

    fun arrayElem0(arrayRef: Long): Long = arrayRef * 8L
    fun arrayLength(arrayRef: Long): Int = arrayLength(arrayRef, 1)

    fun arrayLength(arrayRef: Long, elemSize: Int): Int {
        require(arrayRef in 9..0xFFFFFFFFL && elemSize > 0) { "Invalid array reference or element size" }
        val offset = arrayRef * 8L
        val length = imageLength()
        require(length in StructSpec.HDR_SIZE_BYTES.toLong()..segment.byteSize() && offset <= length) {
            "Array reference exceeds mapped block"
        }
        val count = getU32(offset - 8)
        val capacity = getU32(offset - 4)
        require(count <= Int.MAX_VALUE && count <= capacity && capacity <= (length - offset) / elemSize) {
            "Array length or capacity exceeds mapped block"
        }
        return count.toInt()
    }
    fun arrayCapacity(arrayRef: Long): Int = segment.get(
        FFM_LE_INT,
        arrayRef * 8L - StructSpec.ARR_SIZE_BYTES.toLong() + StructSpec.ARR_OFF_CAPACITY.toLong()
    )

    fun digest128Bytes(): ByteArray = readBytes(StructSpec.HDR_OFF_DIGEST.toLong(), 16)

    fun digest128Hex(): String {
        val bytes = digest128Bytes()
        val chars = CharArray(32)
        for (i in 0 until 16) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
    }

    /**
     * Computes the canonical Rev 4 128-bit SHA-256 prefix directly over this MemorySegment
     * using JVM hardware-accelerated MessageDigest with zero heap byte copies.
     */
    fun computeBlockDigest128(len: Long = imageLength()): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        if (len >= StructSpec.HDR_SIZE_BYTES.toLong()) {
            md.update(segment.asSlice(0L, StructSpec.HDR_OFF_DIGEST.toLong()).asByteBuffer())
            md.update(ZERO_16)
            var pos = StructSpec.HDR_SIZE_BYTES.toLong()
            while (pos < len) {
                val take = minOf(DIGEST_CHUNK_BYTES, len - pos)
                md.update(segment.asSlice(pos, take).asByteBuffer())
                pos += take
            }
        } else if (len > 0L) {
            md.update(segment.asSlice(0L, len).asByteBuffer())
        }
        return md.digest().copyOfRange(0, 16)
    }

    /**
     * Verifies the 64-byte Rev 4 block header. When [verifyDigest] is true, requires
     * and verifies the canonical SHA-256 digest.
     */
    fun verifyHeaderAndDigest(
        limits: RsLimits = RsLimits(),
        verifyDigest: Boolean = true,
    ): RsError {
        val size = segment.byteSize()
        if (size < StructSpec.HDR_SIZE_BYTES.toLong()) {
            return RsError(RsStatus.ERR_BAD_LENGTH, 0L, message = "Buffer shorter than 64-byte header")
        }
        if (segment.get(FFM_LE_LONG, 0L) != MAGIC_LE_LONG) {
            return RsError(RsStatus.ERR_BAD_MAGIC, 0L, message = "Magic is not RKSTRUCT")
        }
        val major = getU16(StructSpec.HDR_OFF_MAJOR.toLong())
        if (major != StructSpec.MAJOR_VERSION) {
            return RsError(RsStatus.ERR_UNSUPPORTED_VERSION, StructSpec.HDR_OFF_MAJOR.toLong())
        }
        val features = features()
        if ((features and StructSpec.FEAT_KNOWN_MASK.inv()) != 0) {
            return RsError(RsStatus.ERR_UNKNOWN_FEATURE, StructSpec.HDR_OFF_FEATURES.toLong())
        }
        val imgLen = imageLength()
        val maxLength = minOf(size, limits.maxBytes, StructSpec.MAX_IMAGE_BYTES)
        if (imgLen !in StructSpec.HDR_SIZE_BYTES.toLong()..maxLength || imgLen and 7L != 0L) {
            return RsError(RsStatus.ERR_BAD_LENGTH, StructSpec.HDR_OFF_IMAGE_LENGTH.toLong())
        }
        val sc = shapeCount()
        if (sc < 0 || sc > limits.maxShapes) {
            return RsError(RsStatus.ERR_BAD_SHAPE_TABLE, StructSpec.HDR_OFF_SHAPE_COUNT.toLong())
        }
        val shapeTableError = verifyShapeTableHeader(sc, imgLen)
        if (!shapeTableError.ok) return shapeTableError
        return verifyMappedDigest(imgLen, features, verifyDigest)
    }

    private fun verifyShapeTableHeader(shapeCount: Int, imageLen: Long): RsError {
        val ref = getU32(StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
        if (shapeCount == 0) {
            return if (ref == 0L) {
                RsError.OK
            } else {
                RsError(RsStatus.ERR_BAD_SHAPE_TABLE, StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
            }
        }
        val off = ref * 8L
        val bytes = shapeCount.toLong() * StructSpec.SHAPE_SIZE_BYTES.toLong()
        val valid = ref != 0L && off >= StructSpec.HDR_SIZE_BYTES.toLong() && off <= imageLen && bytes <= imageLen - off
        return if (valid) {
            RsError.OK
        } else {
            RsError(RsStatus.ERR_BAD_SHAPE_TABLE, StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
        }
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private val ZERO_16 = ByteArray(16)
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val DIGEST_CHUNK_BYTES = 1L shl 30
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

        fun isAscii(s: String): Boolean {
            for (i in 0 until s.length) {
                if (s[i].code >= 0x80) return false
            }
            return true
        }

        fun packAsciiPrefix8Le(s: String): Long {
            val n = if (s.length < 8) s.length else 8
            var v = 0L
            for (i in 0 until n) {
                v = v or ((s[i].code.toLong() and 0xFFL) shl (i * 8))
            }
            return v
        }

        fun packAsciiPrefix8Be(s: String): Long = java.lang.Long.reverseBytes(packAsciiPrefix8Le(s))

        fun ofHeap(bytes: ByteArray): FfmBlockView = FfmBlockView(MemorySegment.ofArray(bytes))
    }
}

private fun FfmBlockView.verifyMappedDigest(length: Long, features: Int, required: Boolean): RsError {
    val offset = StructSpec.HDR_OFF_DIGEST.toLong()
    if (features and StructSpec.FEAT_CANONICAL_DIGEST == 0) {
        if (required) return RsError(RsStatus.ERR_DIGEST_MISMATCH, offset)
        if (getI64(offset) != 0L || getI64(offset + 8L) != 0L) return RsError(RsStatus.ERR_NONZERO_RESERVED, offset)
        return RsError.OK
    }
    if (!required) return RsError.OK
    val expected = computeBlockDigest128(length)
    val matches = getI64(offset) == LittleEndianOps.getI64(expected, 0) &&
        getI64(offset + 8L) == LittleEndianOps.getI64(expected, 8)
    return if (matches) RsError.OK else RsError(RsStatus.ERR_DIGEST_MISMATCH, offset)
}

enum class BlockOwnership { OWNED, BORROWED, AUTO }

/**
 * Read-only Rev 4 block with explicit ownership ([BlockOwnership.OWNED], [BlockOwnership.BORROWED],
 * or [BlockOwnership.AUTO]) and reference-counted leases so active readers retain the underlying
 * backing safely across concurrent [close] calls and release deterministically on cancellation.
 */
class MappedBlock private constructor(
    private val backingView: FfmBlockView,
    private val channel: FileChannel?,
    private val arena: Arena?,
    val ownership: BlockOwnership,
) : AutoCloseable {
    private val state = AtomicInteger(1)

    val isClosed: Boolean get() = (state.get() and CLOSED_BIT) != 0

    val activeBorrows: Int
        get() {
            val cur = state.get()
            val refs = cur and REF_MASK
            return if ((cur and CLOSED_BIT) != 0) refs else maxOf(0, refs - 1)
        }

    val view: FfmBlockView
        get() {
            check(!isClosed) { "MappedBlock is closed" }
            return backingView
        }

    val byteSize: Long get() = view.byteSize()

    class Lease internal constructor(private val owner: MappedBlock) : AutoCloseable {
        private val released = AtomicBoolean(false)

        val isClosed: Boolean get() = released.get()

        val view: FfmBlockView
            get() {
                check(!released.get()) { "MappedBlock.Lease is closed" }
                return owner.backingView
            }

        override fun close() {
            if (released.compareAndSet(false, true)) {
                owner.releaseRef()
            }
        }
    }

    /**
     * Retains a read lease keeping the underlying arena/channel alive even if [close] is invoked
     * concurrently. Returns `null` if this block is already closed.
     */
    fun retain(): Lease? {
        while (true) {
            val cur = state.get()
            if ((cur and CLOSED_BIT) != 0) return null
            val refs = cur and REF_MASK
            check(refs < REF_MASK) { "MappedBlock borrow count overflow" }
            if (state.compareAndSet(cur, refs + 1)) return Lease(this)
        }
    }

    inline fun <R> withRetained(block: (FfmBlockView) -> R): R {
        val lease = retain() ?: throw IllegalStateException("MappedBlock is closed")
        return try {
            block(lease.view)
        } finally {
            lease.close()
        }
    }

    override fun close() {
        while (true) {
            val cur = state.get()
            if ((cur and CLOSED_BIT) != 0) return
            val nextRefs = (cur and REF_MASK) - 1
            if (state.compareAndSet(cur, CLOSED_BIT or nextRefs)) {
                if (nextRefs == 0) destroyBacking()
                return
            }
        }
    }

    private fun releaseRef() {
        while (true) {
            val cur = state.get()
            val closedBit = cur and CLOSED_BIT
            val nextRefs = (cur and REF_MASK) - 1
            check(nextRefs >= 0) { "MappedBlock refcount underflow" }
            if (state.compareAndSet(cur, closedBit or nextRefs)) {
                if (closedBit != 0 && nextRefs == 0) destroyBacking()
                return
            }
        }
    }

    private fun destroyBacking() {
        var failure: Throwable? = null
        try {
            arena?.close()
        } catch (t: Throwable) {
            failure = t
        }
        try {
            channel?.close()
        } catch (t: Throwable) {
            if (failure == null) failure = t else failure.addSuppressed(t)
        }
        if (failure != null) throw failure
    }

    companion object {
        private const val CLOSED_BIT: Int = Int.MIN_VALUE
        private const val REF_MASK: Int = Int.MAX_VALUE

        fun openReadOnly(
            path: Path,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            val channel = FileChannel.open(path, StandardOpenOption.READ)
            var arena: Arena? = null
            var mapped = false
            try {
                val fileSize = channel.size()
                require(fileSize >= StructSpec.HDR_SIZE_BYTES.toLong() && fileSize <= limits.maxBytes) {
                    "MappedBlock invalid file size $fileSize for $path (limit=${limits.maxBytes})"
                }
                arena = Arena.ofShared()
                val segment = channel.map(FileChannel.MapMode.READ_ONLY, 0L, fileSize, arena)
                val view = FfmBlockView(segment)
                val err = view.verifyHeaderAndDigest(limits = limits, verifyDigest = verifyDigest)
                require(err.ok) {
                    "MappedBlock header verification failed for $path: ${err.code} at ${err.byteOffset}" +
                        if (err.message.isNotEmpty()) " (${err.message})" else ""
                }
                val block = MappedBlock(view, channel, arena, BlockOwnership.OWNED)
                mapped = true
                return block
            } finally {
                if (!mapped) {
                    runCatching { arena?.close() }
                    runCatching { channel.close() }
                }
            }
        }

        /**
         * Opens a read-only memory-mapped Rev 4 block backed by a GC-managed [Arena.ofAuto] and
         * closes the underlying [FileChannel] immediately after `mmap` succeeds.
         */
        fun openReadOnlyAuto(
            path: Path,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            FileChannel.open(path, StandardOpenOption.READ).use { channel ->
                val fileSize = channel.size()
                require(fileSize >= StructSpec.HDR_SIZE_BYTES.toLong() && fileSize <= limits.maxBytes) {
                    "MappedBlock invalid file size $fileSize for $path (limit=${limits.maxBytes})"
                }
                val segment = channel.map(FileChannel.MapMode.READ_ONLY, 0L, fileSize, Arena.ofAuto())
                val view = FfmBlockView(segment)
                val err = view.verifyHeaderAndDigest(limits = limits, verifyDigest = verifyDigest)
                require(err.ok) {
                    "MappedBlock header verification failed for $path: ${err.code} at ${err.byteOffset}" +
                        if (err.message.isNotEmpty()) " (${err.message})" else ""
                }
                return MappedBlock(view, null, null, BlockOwnership.AUTO)
            }
        }

        /**
         * Copies [bytes] into a deterministically owned off-heap [Arena.ofShared] segment before
         * verification, immune to post-admission caller mutations and unmapped on [close].
         */
        fun fromNativeBytes(
            bytes: ByteArray,
            verifyFull: Boolean = true,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            requireByteLimits(bytes.size, limits)
            val snapshot = if (verifyFull) bytes.copyOf() else bytes
            if (verifyFull) verifyOwnedBytes(snapshot, verifyDigest, limits)
            val arena = Arena.ofShared()
            var owned = false
            try {
                val segment = arena.allocate(snapshot.size.toLong(), 8L)
                MemorySegment.copy(snapshot, 0, segment, FFM_BYTE, 0L, snapshot.size)
                val view = FfmBlockView(segment)
                if (!verifyFull) verifyHeader(view, verifyDigest, limits)
                val block = MappedBlock(view, null, arena, BlockOwnership.OWNED)
                owned = true
                return block
            } finally {
                if (!owned) runCatching { arena.close() }
            }
        }

        /**
         * Copies [bytes] into an off-heap native [Arena.ofAuto] segment (zero retained JVM heap
         * after the caller drops [bytes]) and verifies the immutable copy.
         */
        fun fromNativeBytesAuto(
            bytes: ByteArray,
            verifyFull: Boolean = false,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            requireByteLimits(bytes.size, limits)
            val snapshot = if (verifyFull) bytes.copyOf() else bytes
            if (verifyFull) verifyOwnedBytes(snapshot, verifyDigest, limits)
            val segment = Arena.ofAuto().allocate(snapshot.size.toLong(), 8L)
            MemorySegment.copy(snapshot, 0, segment, FFM_BYTE, 0L, snapshot.size)
            val view = FfmBlockView(segment)
            if (!verifyFull) verifyHeader(view, verifyDigest, limits)
            return MappedBlock(view, null, null, BlockOwnership.AUTO)
        }

        /**
         * Captures an owned defensive snapshot of [bytes], verifies it, and exposes it through an
         * [FfmBlockView]. Mutations to [bytes] after admission cannot corrupt this block.
         */
        fun fromBytes(
            bytes: ByteArray,
            verifyFull: Boolean = true,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            requireByteLimits(bytes.size, limits)
            val snapshot = bytes.copyOf()
            if (verifyFull) {
                verifyOwnedBytes(snapshot, verifyDigest, limits)
                return MappedBlock(FfmBlockView.ofHeap(snapshot), null, null, BlockOwnership.OWNED)
            }
            val view = FfmBlockView.ofHeap(snapshot)
            verifyHeader(view, verifyDigest, limits)
            return MappedBlock(view, null, null, BlockOwnership.OWNED)
        }

        /**
         * Creates an explicit non-owning borrowed view over [segment]. Calling [close] detaches
         * this view without closing the caller's underlying arena.
         */
        fun borrowSegment(
            segment: MemorySegment,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            val view = FfmBlockView(segment)
            verifyHeader(view, verifyDigest, limits)
            return MappedBlock(view, null, null, BlockOwnership.BORROWED)
        }

        /**
         * Creates an explicit non-owning borrowed view over [bytes]. Callers must keep [bytes]
         * immutable for the lifetime of this view; use [fromBytes] for defensive owned snapshots.
         */
        fun borrowBytes(
            bytes: ByteArray,
            verifyFull: Boolean = true,
            verifyDigest: Boolean = true,
            limits: RsLimits = RsLimits(),
        ): MappedBlock {
            requireByteLimits(bytes.size, limits)
            if (verifyFull) {
                verifyOwnedBytes(bytes, verifyDigest, limits)
                return MappedBlock(FfmBlockView.ofHeap(bytes), null, null, BlockOwnership.BORROWED)
            }
            val view = FfmBlockView.ofHeap(bytes)
            verifyHeader(view, verifyDigest, limits)
            return MappedBlock(view, null, null, BlockOwnership.BORROWED)
        }

        private fun requireByteLimits(size: Int, limits: RsLimits) {
            require(size.toLong() in StructSpec.HDR_SIZE_BYTES.toLong()..limits.maxBytes) {
                "MappedBlock invalid byte size $size (limit=${limits.maxBytes})"
            }
        }

        private fun verifyOwnedBytes(bytes: ByteArray, verifyDigest: Boolean, limits: RsLimits) {
            val err = BlockVerifier.verifyOwned(bytes, limits, verifyDigest)
            require(err.ok) {
                "Block verification failed: ${err.code} at ${err.byteOffset}" +
                    if (err.message.isNotEmpty()) " (${err.message})" else ""
            }
        }

        private fun verifyHeader(view: FfmBlockView, verifyDigest: Boolean, limits: RsLimits) {
            val err = view.verifyHeaderAndDigest(limits = limits, verifyDigest = verifyDigest)
            require(err.ok) {
                "Block header verification failed: ${err.code} at ${err.byteOffset}" +
                    if (err.message.isNotEmpty()) " (${err.message})" else ""
            }
        }
    }
}
