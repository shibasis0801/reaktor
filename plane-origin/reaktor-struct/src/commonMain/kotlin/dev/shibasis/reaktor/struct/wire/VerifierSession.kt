package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.MapEntryLayout
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.mapEntryLayout
import dev.shibasis.reaktor.struct.schema.slotSizeAlign
import dev.shibasis.reaktor.struct.schema.validArrayOrMapElem
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

internal class VerifierSession(
    private val image: ByteArray,
    private val payload: ImagePayload,
    private val maxDepth: Int,
    private val shapes: List<ShapeDef>,
    private val layouts: List<RowLayout>,
) {
    fun verifyAny(offset: Int, depth: Int) {
        checkDepth(offset, depth)
        val slot = AnySlot.read(image, offset)
        when (slot.kind) {
            SlotKind.NONE -> payload.zero(offset, 16, RsStatus.ERR_BAD_ANY_SLOT)

            SlotKind.STR, SlotKind.BYTES -> {
                if (slot.element != SlotKind.NONE || slot.shapeId != 0) slot.invalid()
                payload.verifyText(offset, slot.kind, TextLayout.ANY)
            }

            SlotKind.REF, SlotKind.UNION -> verifyAnyShape(slot, depth)

            SlotKind.ARRAY, SlotKind.MAP -> verifyAnyCollection(slot, depth)

            else -> verifyScalar(slot)
        }
    }

    private fun verifyAnyShape(slot: AnySlot, depth: Int) {
        if (slot.element != SlotKind.NONE || slot.length != 0L) slot.invalid()
        if (slot.kind == SlotKind.REF && LittleEndianOps.getI32(image, slot.offset + 12) != 0) slot.invalid()
        shape(slot.shapeId, slot.kind, slot.offset + 2)
        verifySlot(slot.kind, SlotKind.NONE, slot.shapeId, slot.offset + 8, depth)
    }

    private fun verifyAnyCollection(slot: AnySlot, depth: Int) {
        if (slot.length != 0L || LittleEndianOps.getI32(image, slot.offset + 12) != 0) slot.invalid()
        when (slot.element) {
            SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION -> {
                if (slot.shapeId !in 1..shapes.size) slot.invalid(slot.offset + 2)
                shape(slot.shapeId, slot.element, slot.offset + 2)
            }

            else -> if (slot.shapeId != 0) slot.invalid(slot.offset + 2)
        }
        val site = slot.offset + 8
        if (slot.kind == SlotKind.ARRAY) {
            verifyArray(slot.element, slot.shapeId, site, depth)
        } else {
            verifyMap(slot.element, slot.shapeId, site, depth)
        }
    }

    private fun verifyScalar(slot: AnySlot) {
        if (!slot.kind.isScalar) slot.invalid()
        if (slot.element != SlotKind.NONE || slot.shapeId != 0 || slot.length != 0L) slot.invalid()
        if (slot.kind == SlotKind.BOOL) verifyBooleans(slot.offset + 8, 1)
        val size = slot.kind.fixedSize
        payload.zero(slot.offset + 8 + size, 8 - size, RsStatus.ERR_BAD_ANY_SLOT)
    }

    private fun verifySlot(kind: SlotKind, element: SlotKind, aux: Int, offset: Int, depth: Int) {
        checkDepth(offset, depth)
        when (kind) {
            SlotKind.BOOL -> verifyBooleans(offset, 1)
            SlotKind.FIXED_ARRAY -> verifyFixedArray(element, offset, aux)
            SlotKind.STR, SlotKind.BYTES -> payload.verifyText(offset, kind, TextLayout.FIELD)
            SlotKind.STRUCT -> verifyRow(aux, offset, depth + 1)
            SlotKind.REF -> verifyRef(aux, offset, depth)
            SlotKind.ARRAY -> verifyArray(element, aux, offset, depth + 1)
            SlotKind.MAP -> verifyMap(element, aux, offset, depth + 1)
            SlotKind.ANY -> verifyAny(offset, depth + 1)
            SlotKind.UNION -> verifyUnion(aux, offset, depth)
            else -> if (!kind.isScalar) rejectWire(RsStatus.ERR_INVALID_SHAPE, offset.toLong())
        }
    }

    private fun verifyFixedArray(element: SlotKind, offset: Int, count: Int) {
        if (element == SlotKind.BOOL) verifyBooleans(offset, count)
    }

    private fun verifyBooleans(offset: Int, count: Int) {
        for (index in 0 until count) {
            val position = offset + index
            if (image[position].toUByte() > 1u) rejectWire(RsStatus.ERR_INVALID_BOOL, position.toLong())
        }
    }

    private fun verifyRef(id: Int, offset: Int, depth: Int) {
        val shape = shape(id, SlotKind.REF, offset)
        val row = payload.rowOffset(offset, shape.rowSize, shape.alignment)
        verifyRow(id, row, depth + 1)
    }

    private fun verifyUnion(id: Int, offset: Int, depth: Int) {
        val shape = shape(id, SlotKind.UNION, offset)
        val tag = LittleEndianOps.getU32(image, offset)
        if (tag !in 1..shape.fields.size.toLong()) rejectWire(RsStatus.ERR_BAD_ANY_SLOT, offset.toLong())
        verifyRef(shape.fields[tag.toInt() - 1].aux, offset + 4, depth)
    }

    private fun verifyRow(id: Int, offset: Int, depth: Int) {
        checkDepth(offset, depth)
        val layout = layouts[id - 1]
        if (!layout.needsVerification) return
        val shape = shapes[id - 1]
        val presence = offset + shape.presenceOffset
        verifyPresence(shape.optionalCount, presence)
        for (index in shape.fields.indices) {
            val field = shape.fields[index]
            val slot = offset + field.offset
            if (isPresent(field, presence)) {
                verifySlot(field.kind, field.elemKind, field.aux, slot, depth)
            } else {
                payload.zero(slot, layout.fieldSizes[index])
            }
        }
        for (index in layout.padding.indices step 2) {
            val start = offset + layout.padding[index]
            val end = start + layout.padding[index + 1]
            for (byte in start until end) {
                if (image[byte].toInt() != 0) rejectWire(RsStatus.ERR_NONZERO_PADDING, byte.toLong())
            }
        }
    }

    private fun verifyPresence(count: Int, presence: Int) {
        val bits = count and 7
        if (bits == 0) return
        val last = presence + (count ushr 3)
        if (image[last].toUByte().toInt() ushr bits != 0) rejectWire(RsStatus.ERR_NONZERO_PADDING, last.toLong())
    }

    private fun isPresent(field: FieldDef, presence: Int): Boolean {
        val bit = (field.presence and 0x7fff) - 1
        return bit < 0 || image[presence + (bit ushr 3)].toInt() and (1 shl (bit and 7)) != 0
    }

    private fun verifyArray(kind: SlotKind, id: Int, site: Int, depth: Int) {
        if (!validArrayOrMapElem(kind)) rejectWire(RsStatus.ERR_BAD_ARRAY, site.toLong())
        val layout = slotSizeAlign(kind, SlotKind.NONE, id, shapes)
        if (layout == null || layout.size == 0) rejectWire(RsStatus.ERR_BAD_ARRAY, site.toLong())
        val elements = payload.elements(site, layout.size, layout.align)
        if (kind.isScalar && kind != SlotKind.BOOL) return
        if (kind == SlotKind.STRUCT) {
            checkDepth(elements.offset, depth + 1)
            if (!layouts[id - 1].needsVerification) return
        }
        for (index in 0 until elements.length) {
            verifySlot(kind, SlotKind.NONE, id, elements.offset + index * elements.stride, depth)
        }
    }

    private fun verifyMap(kind: SlotKind, id: Int, site: Int, depth: Int) {
        if (!validArrayOrMapElem(kind)) rejectWire(RsStatus.ERR_BAD_ARRAY, site.toLong())
        val layout = mapEntryLayout(kind, id, shapes) ?: rejectWire(RsStatus.ERR_BAD_ARRAY, site.toLong())
        val elements = payload.elements(site, layout.entrySize, layout.entryAlign)
        verifyMapEntries(kind, id, depth, elements, layout)
    }

    private fun verifyMapEntries(kind: SlotKind, id: Int, depth: Int, elements: Elements, layout: MapEntryLayout) {
        val size = checkNotNull(slotSizeAlign(kind, SlotKind.NONE, id, shapes)).size
        val tail = layout.valOff + size
        var previous = -1
        for (index in 0 until elements.length) {
            val entry = elements.offset + index * elements.stride
            payload.verifyText(entry, SlotKind.STR, TextLayout.FIELD)
            if (previous >= 0 && payload.compareKeys(previous, entry) >= 0) {
                rejectWire(RsStatus.ERR_DUPLICATE_MAP_KEY, entry.toLong())
            }
            previous = entry
            payload.zero(entry + 16, layout.valOff - 16)
            verifySlot(kind, SlotKind.NONE, id, entry + layout.valOff, depth)
            payload.zero(entry + tail, elements.stride - tail)
        }
    }

    private fun shape(id: Int, kind: SlotKind, offset: Int): ShapeDef {
        val shape = shapes.getOrNull(id - 1) ?: rejectWire(RsStatus.ERR_INVALID_SHAPE, offset.toLong())
        val union = shape.flags and StructSpec.SFLAG_UNION != 0
        if (union != (kind == SlotKind.UNION)) rejectWire(RsStatus.ERR_INVALID_SHAPE, offset.toLong())
        return shape
    }

    private fun checkDepth(offset: Int, depth: Int) {
        if (depth > maxDepth) rejectWire(RsStatus.ERR_OVERLAP_OWNERSHIP, offset.toLong())
    }
}

private data class AnySlot(
    val offset: Int,
    val kind: SlotKind,
    val element: SlotKind,
    val shapeId: Int,
    val length: Long,
) {
    fun invalid(at: Int = offset): Nothing = rejectWire(RsStatus.ERR_BAD_ANY_SLOT, at.toLong())

    companion object {
        fun read(image: ByteArray, offset: Int): AnySlot {
            val kind = SlotKind.fromCode(image[offset].toUByte().toInt())
            val element = SlotKind.fromCode(image[offset + 1].toUByte().toInt())
            if (kind == null || element == null) rejectWire(RsStatus.ERR_BAD_ANY_SLOT, offset.toLong())
            val shapeId = LittleEndianOps.getU16(image, offset + 2)
            val length = LittleEndianOps.getU32(image, offset + 4)
            return AnySlot(offset, kind, element, shapeId, length)
        }
    }
}
