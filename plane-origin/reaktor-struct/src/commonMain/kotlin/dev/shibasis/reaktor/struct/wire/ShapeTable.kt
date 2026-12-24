package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.crypto.Utf8Validator
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.alignUpLong
import dev.shibasis.reaktor.struct.memory.bytesAllZero
import dev.shibasis.reaktor.struct.memory.compareUnsignedUtf8
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

internal class ShapeTable(
    private val image: ByteArray,
    private val length: Int,
    private val owned: OwnershipBitmap,
) {
    fun read(maxShapes: Int): List<ShapeDef> {
        val count = u32(StructSpec.HDR_OFF_SHAPE_COUNT)
        val ref = u32(StructSpec.HDR_OFF_SHAPE_TABLE_REF)
        val max = minOf(maxShapes, StructSpec.MAX_SHAPES).toLong()
        if (count > max || (count == 0L && ref != 0L)) {
            rejectWire(RsStatus.ERR_BAD_SHAPE_TABLE, StructSpec.HDR_OFF_SHAPE_COUNT.toLong())
        }
        if (count == 0L) return emptyList()
        val offset = claim(
            StructSpec.HDR_OFF_SHAPE_TABLE_REF,
            count * StructSpec.SHAPE_SIZE_BYTES,
            RsStatus.ERR_BAD_SHAPE_TABLE,
        )
        return List(count.toInt()) { readShape(offset + it * StructSpec.SHAPE_SIZE_BYTES) }
    }

    private fun readShape(offset: Int): ShapeDef {
        val alignPower = byte(offset + StructSpec.SHAPE_OFF_ALIGNMENT_POW2)
        if (alignPower > 6) invalid(offset + StructSpec.SHAPE_OFF_ALIGNMENT_POW2)
        val align = 1 shl alignPower
        val flags = byte(offset + StructSpec.SHAPE_OFF_FLAGS)
        if (flags and StructSpec.SFLAG_KNOWN_MASK.inv() != 0) invalid(offset + StructSpec.SHAPE_OFF_FLAGS)
        val rowSize = u32(offset + StructSpec.SHAPE_OFF_ROW_SIZE)
        if (rowSize !in 1L..length.toLong() || rowSize % align != 0L) invalid(offset + StructSpec.SHAPE_OFF_ROW_SIZE)
        val optionalCount = u16(offset + StructSpec.SHAPE_OFF_OPTIONAL_COUNT)
        if (optionalCount > StructSpec.MAX_OPTIONAL_FIELDS) invalid(offset + StructSpec.SHAPE_OFF_OPTIONAL_COUNT)
        return ShapeDef(
            name = readName(offset + StructSpec.SHAPE_OFF_NAME_REF, u16(offset + StructSpec.SHAPE_OFF_NAME_LENGTH)),
            rowSize = rowSize.toInt(),
            alignment = align,
            flags = flags,
            optionalCount = optionalCount,
            presenceOffset = LittleEndianOps.getI32(image, offset + StructSpec.SHAPE_OFF_PRESENCE_OFFSET),
            fingerprint = LittleEndianOps.getI64(image, offset + StructSpec.SHAPE_OFF_FINGERPRINT),
            fields = readFields(offset),
        )
    }

    private fun readFields(shape: Int): MutableList<FieldDef> {
        val count = u16(shape + StructSpec.SHAPE_OFF_FIELD_COUNT)
        if (count == 0) return mutableListOf()
        val start = claim(shape + StructSpec.SHAPE_OFF_FIELDS_REF, count.toLong() * StructSpec.FIELD_SIZE_BYTES)
        val fields = ArrayList<FieldDef>(count)
        for (index in 0 until count) {
            val offset = start + index * StructSpec.FIELD_SIZE_BYTES
            val field = readField(offset)
            if (index > 0 && compareUnsignedUtf8(fields[index - 1].name, field.name) >= 0) invalid(offset)
            fields.add(field)
        }
        return fields
    }

    private fun readField(offset: Int): FieldDef {
        val kind = SlotKind.fromCode(byte(offset + StructSpec.FIELD_OFF_KIND)) ?: invalid(offset)
        val element = SlotKind.fromCode(byte(offset + StructSpec.FIELD_OFF_ELEMENT_KIND)) ?: invalid(offset)
        val acceptsElement = kind == SlotKind.ARRAY || kind == SlotKind.MAP || kind == SlotKind.FIXED_ARRAY
        val nameLength = u16(offset + StructSpec.FIELD_OFF_NAME_LENGTH)
        if (kind == SlotKind.NONE || nameLength == 0) invalid(offset)
        if (!acceptsElement && element != SlotKind.NONE) invalid(offset)
        return FieldDef(
            readName(offset + StructSpec.FIELD_OFF_NAME_REF, nameLength),
            kind,
            element,
            LittleEndianOps.getI32(image, offset + StructSpec.FIELD_OFF_OFFSET),
            u16(offset + StructSpec.FIELD_OFF_AUX),
            u16(offset + StructSpec.FIELD_OFF_PRESENCE),
        )
    }

    private fun readName(site: Int, length: Int): String {
        if (length == 0) return ""
        val padded = alignUpLong(length.toLong(), 8L)
        val offset = claim(site, padded)
        if (!bytesAllZero(image, offset + length, padded.toInt() - length)) {
            rejectWire(RsStatus.ERR_NONZERO_PADDING, offset.toLong() + length)
        }
        val bad = Utf8Validator.findInvalidOffset(image, offset, length)
        if (bad >= 0) rejectWire(RsStatus.ERR_INVALID_UTF8, offset.toLong() + bad)
        return image.decodeToString(offset, offset + length)
    }

    private fun claim(site: Int, size: Long, status: RsStatus = RsStatus.ERR_INVALID_SHAPE): Int {
        val offset = u32(site) * 8L
        if (offset < StructSpec.HDR_SIZE_BYTES || offset > length || size > length - offset) {
            rejectWire(status, site.toLong())
        }
        if (!owned.claim(offset, size)) rejectWire(RsStatus.ERR_OVERLAP_OWNERSHIP, offset)
        return offset.toInt()
    }

    private fun u16(offset: Int): Int = LittleEndianOps.getU16(image, offset)
    private fun u32(offset: Int): Long = LittleEndianOps.getU32(image, offset)
    private fun byte(offset: Int): Int = image[offset].toInt() and 0xff
    private fun invalid(offset: Int): Nothing = rejectWire(RsStatus.ERR_INVALID_SHAPE, offset.toLong())
}
