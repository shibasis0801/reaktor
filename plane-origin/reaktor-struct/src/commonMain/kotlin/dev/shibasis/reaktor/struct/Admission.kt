@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.struct.crypto.ChunkDigest
import dev.shibasis.reaktor.struct.delta.RsDelta
import dev.shibasis.reaktor.struct.dynamic.BlockDocument
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.Str16
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import dev.shibasis.reaktor.struct.wire.DigestCheck
import kotlin.concurrent.atomics.AtomicBoolean

enum class Admission { REMOTE, LOCAL_FILE }

enum class BufferOwnership { OWNED, BORROWED }

/** Scoped, deterministically closeable borrow over a [VerifiedImage]'s immutable snapshot. */
class BorrowedImage internal constructor(
    private val backing: ByteArray,
    val rootShapeId: Int,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val ownership: BufferOwnership get() = BufferOwnership.BORROWED
    val isClosed: Boolean get() = closed.load()

    val imageLength: Int
        get() {
            ensureOpen()
            return backing.size
        }

    fun copyBytes(): ByteArray {
        ensureOpen()
        return backing.copyOf()
    }

    fun copySlice(offset: Int, length: Int): ByteArray {
        ensureOpen()
        requireSliceBounds(backing.size, offset, length)
        return backing.copyOfRange(offset, offset + length)
    }

    fun arrayLength(ref: Long, elemSize: Int): Int {
        ensureOpen()
        return arrayBounds(backing, ref, elemSize).length
    }

    fun arrayLength(ref: Int, elemSize: Int): Int = arrayLength(ref.toLong() and 0xFFFFFFFFL, elemSize)

    internal fun readI32(offset: Int): Int {
        ensureOpen()
        return LittleEndianOps.getI32(backing, offset)
    }

    internal fun readI64(offset: Int): Long {
        ensureOpen()
        return LittleEndianOps.getI64(backing, offset)
    }

    override fun close() {
        closed.store(true)
    }

    private fun ensureOpen() {
        check(!closed.load()) { "BorrowedImage is closed" }
    }
}

/** Owns a private verified snapshot and returns a copy when exporting its bytes. */
class VerifiedImage internal constructor(
    private val image: ByteArray,
    val rootShapeId: Int,
    private val rootShape: ShapeDef?,
    private val shapes: List<ShapeDef>,
    private val remoteLimits: RsLimits?,
    sidecar: ChunkDigest? = null,
) {
    val chunks: ChunkDigest by lazy { sidecar ?: ChunkDigest.compute(image) }
    val ownership: BufferOwnership get() = BufferOwnership.OWNED
    val bytes: ByteArray get() = image.copyOf()
    val imageLength: Int get() = image.size

    internal fun diffTo(next: VerifiedImage): RsDelta? = RsDelta.diffV2(image, next.image)
    internal fun fullFrame(header: RffiHeader): RffiFrame = RffiFrame(header, image)
    internal fun validForRemote(limits: RsLimits): Boolean =
        remoteLimits == limits || BlockVerifier.verifyExternal(image, limits).ok

    /** A failed patch or admission never changes this snapshot or any outstanding borrows. */
    fun patched(delta: RsDelta, limits: RsLimits = RsLimits()): VerifiedImage? = try {
        val candidate = delta.candidate(image, limits.maxBytes)
        BlockTemplate.admitOwned(candidate, rootShapeId, Admission.REMOTE, limits) {
            chunks.rehash(candidate, delta.changedRanges(), image)
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    fun copySlice(offset: Int, length: Int): ByteArray {
        requireSliceBounds(image.size, offset, length)
        return image.copyOfRange(offset, offset + length)
    }

    fun toStruct(): Struct = BlockDocument.openPreverifiedOwned(
        ownedBytes = image,
        shapes = shapes,
        features = LittleEndianOps.getI32(image, StructSpec.HDR_OFF_FEATURES),
    )

    fun borrow(): BorrowedImage = BorrowedImage(image, rootShapeId)

    inline fun <R> withBorrow(block: (BorrowedImage) -> R): R {
        val borrowed = borrow()
        return try {
            block(borrowed)
        } finally {
            borrowed.close()
        }
    }

    fun arrayLength(ref: Long, elemSize: Int): Int = arrayBounds(image, ref, elemSize).length

    fun arrayLength(ref: Int, elemSize: Int): Int = arrayLength(ref.toLong() and 0xFFFFFFFFL, elemSize)

    internal fun readU16(offset: Int): Int = LittleEndianOps.getU16(image, offset)
    internal fun readStr16(offset: Int): String = Str16.read(image, offset)
    internal fun hasRootShape(shape: ShapeDef): Boolean = rootShape == shape
    internal fun readI32(offset: Int): Int = LittleEndianOps.getI32(image, offset)
    internal fun readI64(offset: Int): Long = LittleEndianOps.getI64(image, offset)
}

internal data class ArrayBounds(val offset: Int, val length: Int)

internal fun requireSliceBounds(totalSize: Int, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= totalSize - length) {
        "Invalid slice bounds: offset=$offset, length=$length, size=$totalSize"
    }
}

internal fun arrayBounds(image: ByteArray, ref: Long, elemSize: Int): ArrayBounds {
    require(ref in 9..0xFFFFFFFFL && elemSize > 0) { "Invalid array reference or element size" }
    val offset = ref * 8L
    require(offset <= image.size.toLong()) { "Array reference exceeds image" }
    val length = LittleEndianOps.getU32(image, (offset - 8).toInt())
    val capacity = LittleEndianOps.getU32(image, (offset - 4).toInt())
    require(length <= capacity && capacity <= (image.size.toLong() - offset) / elemSize) {
        "Array length or capacity exceeds image"
    }
    return ArrayBounds(offset.toInt(), length.toInt())
}

object BlockTemplate {
    fun admit(bytes: ByteArray, rootShapeId: Int, admission: Admission): VerifiedImage? =
        admit(bytes, 0, bytes.size, rootShapeId, admission, RsLimits())

    fun admit(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        rootShapeId: Int,
        admission: Admission,
        limits: RsLimits = RsLimits(),
    ): VerifiedImage? {
        if (offset < 0 || length < 0 || offset > bytes.size - length) return null
        if (length.toLong() !in StructSpec.HDR_SIZE_BYTES.toLong()..limits.maxBytes) return null
        return admitOwned(bytes.copyOfRange(offset, offset + length), rootShapeId, admission, limits)
    }

    internal fun admitOwned(
        snapshot: ByteArray,
        rootShapeId: Int,
        admission: Admission,
        limits: RsLimits,
        chunks: () -> ChunkDigest? = { null },
    ): VerifiedImage? {
        if (snapshot.size.toLong() !in StructSpec.HDR_SIZE_BYTES.toLong()..limits.maxBytes) return null
        if (LittleEndianOps.getI64(snapshot, StructSpec.HDR_OFF_IMAGE_LENGTH) != snapshot.size.toLong()) return null
        val remote = admission == Admission.REMOTE
        val digest = if (remote) DigestCheck.REQUIRED else DigestCheck.IF_PRESENT
        val (shapes, error) = BlockVerifier.verifyShapes(
            image = snapshot,
            limits = limits,
            digest = digest,
            requireExactLength = true,
            verifyFingerprints = remote,
        )
        if (!error.ok || rootShapeId !in 0..shapes.size) return null
        if (LittleEndianOps.getU16(snapshot, StructSpec.HDR_OFF_ROOT_ANY + 2) != rootShapeId) return null
        return VerifiedImage(
            snapshot, rootShapeId, shapes.getOrNull(rootShapeId - 1), shapes, limits.takeIf { remote }, chunks(),
        )
    }
}
