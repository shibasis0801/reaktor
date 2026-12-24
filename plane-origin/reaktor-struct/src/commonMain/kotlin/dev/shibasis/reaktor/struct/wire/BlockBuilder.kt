package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.alignToPow2
import dev.shibasis.reaktor.struct.memory.alignUpInt
import dev.shibasis.reaktor.struct.schema.CanonicalShapes
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.validateDeclaration
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

/**
 * Pre-baked Rev 4 header + shape table prefix for static schemas.
 *
 * Creating a [BlockBuilder] via [BlockBuilder.fromTemplate] copies the entire shape table in a
 * single array copy instead of re-computing canonical shape fingerprints and re-encoding field names.
 */
class BlockTemplate internal constructor(
    val features: Int,
    private val prefix: ByteArray,
    private val identities: LongArray,
) {
    val prefixBytes: ByteArray get() = prefix.copyOf()
    val shapeFingerprints: LongArray get() = identities.copyOf()
    internal val prefixSize: Int get() = prefix.size

    internal fun writePrefix(destination: ByteArray) {
        prefix.copyInto(destination)
    }

    /** Check the full owned image, then bind its recomputed fingerprints to this exact schema. */
    fun admitRoot(bytes: ByteArray, expectedRootShapeId: Int): Pair<ByteArray, Int>? {
        if (bytes.size.toLong() !in StructSpec.HDR_SIZE_BYTES.toLong()..RsLimits().maxBytes) return null
        val image = bytes.copyOf()
        val offset = verifyAndRootOffset(image, expectedRootShapeId)
        return if (offset < 0) null else image to offset
    }

    /** A resealed digest alone cannot authorize a fast-path row offset. */
    fun verifyAndRootOffset(bytes: ByteArray, expectedRootShapeId: Int, verifyDigest: Boolean = true): Int {
        if (expectedRootShapeId !in 1..identities.size) return -1
        val digest = if (verifyDigest) DigestCheck.REQUIRED else DigestCheck.IF_PRESENT
        val (parsed, error) = BlockVerifier.verifyShapes(
            bytes, RsLimits(), digest, requireExactLength = true, verifyFingerprints = true,
        )
        if (!error.ok || parsed.size != identities.size) return -1
        if (parsed.indices.any { parsed[it].fingerprint != identities[it] }) return -1
        val root = StructSpec.HDR_OFF_ROOT_ANY
        if (bytes[root].toInt() != SlotKind.REF.code) return -1
        if (LittleEndianOps.getU16(bytes, root + 2) != expectedRootShapeId) return -1
        return (LittleEndianOps.getU32(bytes, root + 8) * 8L).toInt()
    }

    /** Reads the 16-byte canonical digest directly from header bytes `48..63` (zero-hash fast path). */
    fun readDigest16(bytes: ByteArray): ByteArray =
        if (bytes.size >= StructSpec.HDR_SIZE_BYTES &&
            (LittleEndianOps.getI32(bytes, StructSpec.HDR_OFF_FEATURES) and StructSpec.FEAT_CANONICAL_DIGEST) != 0
        ) {
            bytes.copyOfRange(StructSpec.HDR_OFF_DIGEST, StructSpec.HDR_OFF_DIGEST + 16)
        } else {
            Sha256.blockDigest128(bytes)
        }
}

// Generated codecs call the typed builder methods directly.
@Suppress("TooManyFunctions")
class BlockBuilder(
    val features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
    initialCap: Int = 4096,
) {
    private class InternSlot(val len: Int, val prefix8: Long, val ref: Int)

    private var buf = ByteArray(maxOf(initialCap, StructSpec.HDR_SIZE_BYTES))
    private var cursor = StructSpec.HDR_SIZE_BYTES
    private var shapesWritten = false
    private val _shapes = ArrayList<ShapeDef>()
    private val internPool = HashMap<String, InternSlot>()
    private val internEnabled = (features and StructSpec.FEAT_STRING_INTERN_POOL) != 0

    val shapes: List<ShapeDef> get() = _shapes
    val rawBuffer: ByteArray get() = buf
    val size: Int get() = cursor

    init {
        require(features and StructSpec.FEAT_KNOWN_MASK.inv() == 0) { "Unsupported struct features" }
        StructSpec.MAGIC_BYTES.copyInto(buf, StructSpec.HDR_OFF_MAGIC)
        LittleEndianOps.putU16(buf, StructSpec.HDR_OFF_MAJOR, StructSpec.MAJOR_VERSION)
        LittleEndianOps.putU16(buf, StructSpec.HDR_OFF_MINOR, StructSpec.MINOR_VERSION)
        LittleEndianOps.putI32(buf, StructSpec.HDR_OFF_FEATURES, features)
    }

    private fun ensureCapacity(needed: Int) {
        require(needed >= 0) { "Block size overflow" }
        if (needed <= buf.size) return
        var cap = buf.size
        while (cap < needed) cap = if (cap > Int.MAX_VALUE / 2) needed else cap * 2
        buf = buf.copyOf(cap)
    }

    fun addShape(shape: ShapeDef): Int {
        check(!shapesWritten) { "Shape table already sealed" }
        require(_shapes.size < StructSpec.MAX_SHAPES)
        _shapes.add(shape)
        return _shapes.size
    }

    /** Reserves a shape ID slot before fields are populated (enables self-recursive `SlotKind.REF` shapes). */
    fun reserveShape(name: String, flags: Int = 0): Int = addShape(ShapeDef(name = name, flags = flags))

    /** Populates and finalizes a previously reserved shape ID. */
    fun finalizeReservedShape(shapeId: Int, fields: List<FieldDef>) {
        check(!shapesWritten) { "Shape table already sealed" }
        val s = _shapes[shapeId - 1]
        s.fields = fields.toMutableList()
        s.finalizeLayout(_shapes)
    }

    fun writeShapeTable() {
        if (shapesWritten) return
        _shapes.forEach { it.validateDeclaration() }
        shapesWritten = true
        val sc = _shapes.size
        LittleEndianOps.putI32(buf, StructSpec.HDR_OFF_SHAPE_COUNT, sc)
        if (sc == 0) {
            LittleEndianOps.putI32(buf, StructSpec.HDR_OFF_SHAPE_TABLE_REF, 0)
            return
        }

        for (sid in 1..sc) {
            _shapes[sid - 1].fingerprint = CanonicalShapes.fingerprint(_shapes, sid)
        }

        val tableOff = allocHeap(sc * StructSpec.SHAPE_SIZE_BYTES, 8)
        LittleEndianOps.putI32(buf, StructSpec.HDR_OFF_SHAPE_TABLE_REF, tableOff ushr 3)

        for (i in 0 until sc) {
            writeShapeEntry(_shapes[i], tableOff + i * StructSpec.SHAPE_SIZE_BYTES)
        }
    }

    private fun aligned(offset: Long, alignment: Int): Int {
        require(alignment > 0 && alignment and (alignment - 1) == 0)
        val mask = maxOf(8, alignment) - 1L
        val end = (offset + mask) and mask.inv()
        require(end in 0..Int.MAX_VALUE.toLong()) { "Block exceeds platform limit" }
        return end.toInt()
    }

    fun allocHeap(size: Int, align: Int = 8): Int {
        require(size >= 0)
        val off = aligned(cursor.toLong(), align)
        val end = aligned(off.toLong() + size, 8)
        ensureCapacity(end)
        buf.fill(0, cursor, end)
        cursor = end
        return off
    }

    fun writeStr16(slotOffset: Int, value: String) {
        val charLen = value.length
        // Zero-alloc fast path for inline ASCII strings (<= 12 bytes).
        if (charLen <= StructSpec.STR_INLINE_MAX && isAscii(value)) {
            ensureCapacity(slotOffset + 16)
            LittleEndianOps.putI64(buf, slotOffset, 0L)
            LittleEndianOps.putI64(buf, slotOffset + 8, 0L)
            LittleEndianOps.putI32(buf, slotOffset, charLen)
            for (i in 0 until charLen) {
                buf[slotOffset + 4 + i] = value[i].code.toByte()
            }
            return
        }
        // Zero-alloc fast path for intern-pool hits before UTF-8 encoding.
        if (internEnabled) {
            val cached = internPool[value]
            if (cached != null) {
                ensureCapacity(slotOffset + 16)
                LittleEndianOps.putI32(buf, slotOffset, cached.len)
                LittleEndianOps.putI64(buf, slotOffset + 4, cached.prefix8)
                LittleEndianOps.putI32(buf, slotOffset + 12, cached.ref)
                return
            }
        }

        // Zero-alloc fast path for ASCII strings > 12 bytes (avoids intermediate encodeToByteArray()).
        if (isAscii(value)) {
            val at = allocHeap(charLen, 8)
            val b = buf
            for (i in 0 until charLen) {
                b[at + i] = value[i].code.toByte()
            }
            val ref = at ushr 3
            val prefix8 = LittleEndianOps.getI64(b, at)
            ensureCapacity(slotOffset + 16)
            LittleEndianOps.putI32(b, slotOffset, charLen)
            LittleEndianOps.putI64(b, slotOffset + 4, prefix8)
            LittleEndianOps.putI32(b, slotOffset + 12, ref)
            if (internEnabled) {
                internPool[value] = InternSlot(charLen, prefix8, ref)
            }
            return
        }

        val bytes = value.encodeToByteArray()
        val n = bytes.size
        ensureCapacity(slotOffset + 16)
        LittleEndianOps.putI64(buf, slotOffset, 0L)
        LittleEndianOps.putI64(buf, slotOffset + 8, 0L)
        LittleEndianOps.putI32(buf, slotOffset, n)
        if (n <= StructSpec.STR_INLINE_MAX) {
            if (n > 0) bytes.copyInto(buf, slotOffset + 4)
        } else {
            val at = allocHeap(n, 8)
            bytes.copyInto(buf, at)
            val ref = at ushr 3
            val prefix8 = LittleEndianOps.getI64(bytes, 0)
            LittleEndianOps.putI64(buf, slotOffset + 4, prefix8)
            LittleEndianOps.putI32(buf, slotOffset + 12, ref)
            if (internEnabled) {
                internPool[value] = InternSlot(n, prefix8, ref)
            }
        }
    }

    fun writeBytes16(slotOffset: Int, bytes: ByteArray) {
        val n = bytes.size
        ensureCapacity(slotOffset + 16)
        LittleEndianOps.putI64(buf, slotOffset, 0L)
        LittleEndianOps.putI64(buf, slotOffset + 8, 0L)
        LittleEndianOps.putI32(buf, slotOffset, n)
        if (n <= StructSpec.STR_INLINE_MAX) {
            if (n > 0) bytes.copyInto(buf, slotOffset + 4)
        } else {
            val at = allocHeap(n, 8)
            bytes.copyInto(buf, at)
            bytes.copyInto(buf, slotOffset + 4, 0, StructSpec.STR_PREFIX_BYTES)
            LittleEndianOps.putI32(buf, slotOffset + 12, at ushr 3)
        }
    }

    fun allocArray(length: Int, elemSize: Int, elemAlign: Int, capacity: Int = length): Pair<Int, Int> {
        require(length >= 0 && capacity >= 0 && elemSize > 0)
        val cap = maxOf(length, capacity)
        val elem0 = aligned(cursor.toLong() + StructSpec.ARR_SIZE_BYTES, elemAlign)
        val hdr = elem0 - StructSpec.ARR_SIZE_BYTES
        val end = aligned(elem0 + cap.toLong() * elemSize, 8)
        ensureCapacity(end)
        buf.fill(0, cursor, end)
        LittleEndianOps.putI32(buf, hdr + StructSpec.ARR_OFF_LENGTH, length)
        LittleEndianOps.putI32(buf, hdr + StructSpec.ARR_OFF_CAPACITY, cap)
        cursor = end
        return elem0 to (elem0 ushr 3)
    }

    fun putI32Array(elem0: Int, values: IntArray, count: Int = values.size) {
        val b = buf
        var off = elem0
        for (i in 0 until count) {
            LittleEndianOps.putI32(b, off, values[i])
            off += 4
        }
    }

    fun setRootArray(elemKind: SlotKind, shapeId: Int, arrayRef: Int) {
        val r = StructSpec.HDR_OFF_ROOT_ANY
        LittleEndianOps.putI64(buf, r, 0L)
        LittleEndianOps.putI64(buf, r + 8, 0L)
        buf[r] = SlotKind.ARRAY.code.toByte()
        buf[r + 1] = elemKind.code.toByte()
        LittleEndianOps.putU16(buf, r + 2, shapeId)
        LittleEndianOps.putI32(buf, r + 8, arrayRef)
    }

    fun setRootRef(shapeId: Int, rowRef: Int) {
        val r = StructSpec.HDR_OFF_ROOT_ANY
        LittleEndianOps.putI64(buf, r, 0L)
        LittleEndianOps.putI64(buf, r + 8, 0L)
        buf[r] = SlotKind.REF.code.toByte()
        LittleEndianOps.putU16(buf, r + 2, shapeId)
        LittleEndianOps.putI32(buf, r + 8, rowRef)
    }

    fun setRootUnion(unionShapeId: Int, tag: Int, rowRef: Int) {
        val r = StructSpec.HDR_OFF_ROOT_ANY
        LittleEndianOps.putI64(buf, r, 0L)
        LittleEndianOps.putI64(buf, r + 8, 0L)
        buf[r] = SlotKind.UNION.code.toByte()
        LittleEndianOps.putU16(buf, r + 2, unionShapeId)
        LittleEndianOps.putI32(buf, r + 8, tag)
        LittleEndianOps.putI32(buf, r + 12, rowRef)
    }

    fun writeUnionSlot(slotOffset: Int, tag: Int, rowRef: Int) {
        ensureCapacity(slotOffset + 8)
        LittleEndianOps.putI32(buf, slotOffset, tag)
        LittleEndianOps.putI32(buf, slotOffset + 4, rowRef)
    }

    /**
     * Deep-copies a verified Rev 4 `ANY` slot (and its transitive shapes/heap payload) from [srcImage]
     * into [dstAnyOff] inside this builder. Used both to embed arbitrary [dev.shibasis.reaktor.struct.Struct]
     * values into `SlotKind.ANY` fields and to extract standalone blocks back out.
     */
    fun copyAnyFrom(srcImage: ByteArray, srcAnyOff: Int, srcShapes: List<ShapeDef>, dstAnyOff: Int) {
        SlotCopy(srcImage, srcShapes, this).copyRoot(srcAnyOff, dstAnyOff)
    }

    internal fun clearAnySlot(offset: Int) {
        ensureCapacity(offset + 16)
        LittleEndianOps.putI64(buf, offset, 0L)
        LittleEndianOps.putI64(buf, offset + 8, 0L)
    }

    fun setRootMap(valKind: SlotKind, shapeId: Int, mapRef: Int) {
        val r = StructSpec.HDR_OFF_ROOT_ANY
        LittleEndianOps.putI64(buf, r, 0L)
        LittleEndianOps.putI64(buf, r + 8, 0L)
        buf[r] = SlotKind.MAP.code.toByte()
        buf[r + 1] = valKind.code.toByte()
        LittleEndianOps.putU16(buf, r + 2, shapeId)
        LittleEndianOps.putI32(buf, r + 8, mapRef)
    }

    fun allocMap(length: Int, entrySize: Int, entryAlign: Int, capacity: Int = length): Pair<Int, Int> =
        allocArray(length, entrySize, maxOf(8, entryAlign), capacity)

    fun setPresenceBit(rowOff: Int, presenceOffset: Int, bitIndex: Int) {
        val pOff = rowOff + presenceOffset + (bitIndex ushr 3)
        buf[pOff] = ((buf[pOff].toInt() and 0xFF) or (1 shl (bitIndex and 7))).toByte()
    }

    fun putBool(off: Int, v: Boolean) {
        buf[off] = if (v) 1 else 0
    }
    fun putByte(off: Int, v: Byte) {
        buf[off] = v
    }
    fun putI16(off: Int, v: Short) {
        LittleEndianOps.putU16(buf, off, v.toInt() and 0xFFFF)
    }
    fun putU16(off: Int, v: Int) {
        LittleEndianOps.putU16(buf, off, v)
    }
    fun putI32(off: Int, v: Int) {
        LittleEndianOps.putI32(buf, off, v)
    }
    fun putI64(off: Int, v: Long) {
        LittleEndianOps.putI64(buf, off, v)
    }
    fun putF32(off: Int, v: Float) {
        LittleEndianOps.putF32(buf, off, v)
    }
    fun putF64(off: Int, v: Double) {
        LittleEndianOps.putF64(buf, off, v)
    }

    fun finish(): ByteArray {
        if (!shapesWritten) writeShapeTable()
        val finalLen = alignUpInt(cursor, 8)
        ensureCapacity(finalLen)
        if (finalLen > cursor) {
            buf.fill(0, cursor, finalLen)
            cursor = finalLen
        }
        LittleEndianOps.putI64(buf, StructSpec.HDR_OFF_IMAGE_LENGTH, finalLen.toLong())
        if ((features and StructSpec.FEAT_CANONICAL_DIGEST) != 0) {
            val d128 = Sha256.blockDigest128(buf, finalLen)
            d128.copyInto(buf, StructSpec.HDR_OFF_DIGEST)
        } else {
            LittleEndianOps.putI64(buf, StructSpec.HDR_OFF_DIGEST, 0L)
            LittleEndianOps.putI64(buf, StructSpec.HDR_OFF_DIGEST + 8, 0L)
        }
        return buf.copyOf(finalLen)
    }

    fun snapshotTemplate(): BlockTemplate {
        if (!shapesWritten) writeShapeTable()
        val fps = LongArray(_shapes.size) { _shapes[it].fingerprint }
        return BlockTemplate(features, buf.copyOf(cursor), fps)
    }

    private fun isAscii(s: String): Boolean {
        for (i in 0 until s.length) {
            if (s[i].code >= 0x80) return false
        }
        return true
    }

    companion object {
        fun fromTemplate(
            template: BlockTemplate,
            initialCap: Int = maxOf(512, template.prefixSize + 256),
        ): BlockBuilder {
            val b = BlockBuilder(
                features = template.features,
                initialCap = maxOf(initialCap, template.prefixSize),
            )
            template.writePrefix(b.buf)
            b.cursor = template.prefixSize
            b.shapesWritten = true
            return b
        }
    }
}

private fun BlockBuilder.writeShapeEntry(shape: ShapeDef, offset: Int) {
    val nameBytes = shape.name.encodeToByteArray()
    val nameRef = if (nameBytes.isEmpty()) {
        0
    } else {
        val nameOff = allocHeap(nameBytes.size, 8)
        nameBytes.copyInto(rawBuffer, nameOff)
        nameOff ushr 3
    }
    val fieldsRef = writeFieldTable(shape.fields)
    val buffer = rawBuffer
    LittleEndianOps.putI64(buffer, offset + StructSpec.SHAPE_OFF_FINGERPRINT, shape.fingerprint)
    LittleEndianOps.putI32(buffer, offset + StructSpec.SHAPE_OFF_ROW_SIZE, shape.rowSize)
    LittleEndianOps.putU16(buffer, offset + StructSpec.SHAPE_OFF_FIELD_COUNT, shape.fields.size)
    LittleEndianOps.putU16(buffer, offset + StructSpec.SHAPE_OFF_OPTIONAL_COUNT, shape.optionalCount)
    LittleEndianOps.putI32(buffer, offset + StructSpec.SHAPE_OFF_PRESENCE_OFFSET, shape.presenceOffset)
    LittleEndianOps.putI32(buffer, offset + StructSpec.SHAPE_OFF_FIELDS_REF, fieldsRef)
    LittleEndianOps.putI32(buffer, offset + StructSpec.SHAPE_OFF_NAME_REF, nameRef)
    LittleEndianOps.putU16(buffer, offset + StructSpec.SHAPE_OFF_NAME_LENGTH, nameBytes.size)
    buffer[offset + StructSpec.SHAPE_OFF_ALIGNMENT_POW2] = alignToPow2(shape.alignment).toByte()
    buffer[offset + StructSpec.SHAPE_OFF_FLAGS] = shape.flags.toByte()
}

private fun BlockBuilder.writeFieldTable(fields: List<FieldDef>): Int {
    if (fields.isEmpty()) return 0
    val table = allocHeap(fields.size * StructSpec.FIELD_SIZE_BYTES, 8)
    for (index in fields.indices) {
        val field = fields[index]
        val name = field.name.encodeToByteArray()
        val nameOff = allocHeap(name.size, 8)
        val buffer = rawBuffer
        name.copyInto(buffer, nameOff)
        val offset = table + index * StructSpec.FIELD_SIZE_BYTES
        LittleEndianOps.putI32(buffer, offset + StructSpec.FIELD_OFF_NAME_REF, nameOff ushr 3)
        LittleEndianOps.putU16(buffer, offset + StructSpec.FIELD_OFF_NAME_LENGTH, name.size)
        buffer[offset + StructSpec.FIELD_OFF_KIND] = field.kind.code.toByte()
        buffer[offset + StructSpec.FIELD_OFF_ELEMENT_KIND] = field.elemKind.code.toByte()
        LittleEndianOps.putI32(buffer, offset + StructSpec.FIELD_OFF_OFFSET, field.offset)
        LittleEndianOps.putU16(buffer, offset + StructSpec.FIELD_OFF_AUX, field.aux)
        LittleEndianOps.putU16(buffer, offset + StructSpec.FIELD_OFF_PRESENCE, field.presence)
    }
    return table ushr 3
}
