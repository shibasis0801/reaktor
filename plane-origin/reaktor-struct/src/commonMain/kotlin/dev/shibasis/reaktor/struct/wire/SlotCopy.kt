package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.Str16
import dev.shibasis.reaktor.struct.memory.readBytes16
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.mapEntryLayout
import dev.shibasis.reaktor.struct.schema.referencesShape
import dev.shibasis.reaktor.struct.schema.slotSizeAlign
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

internal class SlotCopy(
    private val source: ByteArray,
    private val shapes: List<ShapeDef>,
    private val builder: BlockBuilder,
) {
    private val shapeIds = IntArray(shapes.size + 1)

    fun copyRoot(srcOff: Int, dstOff: Int) {
        for (i in shapes.indices) {
            val shape = shapes[i]
            shapeIds[i + 1] = builder.reserveShape(shape.name, shape.flags)
        }
        for (i in shapes.indices) {
            val src = shapes[i]
            val dst = builder.shapes[shapeIds[i + 1] - 1]
            dst.rowSize = src.rowSize
            dst.alignment = src.alignment
            dst.flags = src.flags
            dst.optionalCount = src.optionalCount
            dst.presenceOffset = src.presenceOffset
            dst.fields = ArrayList(src.fields.size)
            for (field in src.fields) {
                val aux = if (field.referencesShape && field.aux in 1..shapes.size) shapeIds[field.aux] else field.aux
                dst.fields.add(field.copy(aux = aux))
            }
        }
        copyAny(srcOff, dstOff)
    }

    private fun copyAny(srcOff: Int, dstOff: Int) {
        builder.clearAnySlot(dstOff)
        val kind = SlotKind.fromCode(source[srcOff].toInt() and 0xFF) ?: SlotKind.NONE
        if (kind.isScalar) {
            source.copyInto(builder.rawBuffer, dstOff, srcOff, srcOff + 16)
            return
        }
        val shapeId = LittleEndianOps.getU16(source, srcOff + 2)
        when (kind) {
            SlotKind.STR, SlotKind.BYTES -> copyAnyBytes(kind, srcOff, dstOff)

            SlotKind.REF -> {
                val ref = copyRowRef(shapeId, heapOffset(srcOff + 8))
                writeAnyRef(kind, SlotKind.NONE, shapeIds[shapeId], ref, dstOff)
            }

            SlotKind.UNION -> {
                val tag = LittleEndianOps.getI32(source, srcOff + 8)
                val variantId = shapes[shapeId - 1].fields[tag - 1].aux
                val ref = copyRowRef(variantId, heapOffset(srcOff + 12))
                writeAnyRef(kind, SlotKind.NONE, shapeIds[shapeId], tag, dstOff)
                builder.putI32(dstOff + 12, ref)
            }

            SlotKind.ARRAY, SlotKind.MAP -> copyAnyCollection(kind, shapeId, srcOff, dstOff)

            else -> Unit
        }
    }

    private fun copyAnyBytes(kind: SlotKind, srcOff: Int, dstOff: Int) {
        val len = LittleEndianOps.getI32(source, srcOff + 4)
        builder.rawBuffer[dstOff] = kind.code.toByte()
        builder.putI32(dstOff + 4, len)
        if (len <= StructSpec.ANY_STR_INLINE_MAX) {
            if (len > 0) source.copyInto(builder.rawBuffer, dstOff + 8, srcOff + 8, srcOff + 8 + len)
            return
        }
        val srcAt = heapOffset(srcOff + 12)
        val dstAt = builder.allocHeap(len, 8)
        source.copyInto(builder.rawBuffer, dstAt, srcAt, srcAt + len)
        source.copyInto(builder.rawBuffer, dstOff + 8, srcAt, srcAt + StructSpec.ANY_STR_PREFIX_BYTES)
        builder.putI32(dstOff + 12, dstAt ushr 3)
    }

    private fun copyAnyCollection(kind: SlotKind, shapeId: Int, srcOff: Int, dstOff: Int) {
        val elemKind = SlotKind.fromCode(source[srcOff + 1].toInt() and 0xFF) ?: SlotKind.NONE
        val srcElem = heapOffset(srcOff + 8)
        val ref = if (kind == SlotKind.ARRAY) {
            copyArray(srcElem, elemKind, shapeId)
        } else {
            copyMap(srcElem, elemKind, shapeId)
        }
        writeAnyRef(kind, elemKind, shapeIds.getOrElse(shapeId) { 0 }, ref, dstOff)
    }

    private fun writeAnyRef(kind: SlotKind, elemKind: SlotKind, shapeId: Int, ref: Int, dstOff: Int) {
        val dst = builder.rawBuffer
        dst[dstOff] = kind.code.toByte()
        dst[dstOff + 1] = elemKind.code.toByte()
        LittleEndianOps.putU16(dst, dstOff + 2, shapeId)
        LittleEndianOps.putI32(dst, dstOff + 8, ref)
    }

    private fun copyRow(srcOff: Int, shapeId: Int, dstOff: Int) {
        val shape = shapes[shapeId - 1]
        val presenceBytes = (shape.optionalCount + 7) ushr 3
        val srcPresence = srcOff + shape.presenceOffset
        if (presenceBytes > 0) {
            source.copyInto(builder.rawBuffer, dstOff + shape.presenceOffset, srcPresence, srcPresence + presenceBytes)
        }
        for (field in shape.fields) {
            val bit = (field.presence and 0x7FFF) - 1
            if (bit >= 0 && (source[srcPresence + (bit ushr 3)].toInt() ushr (bit and 7) and 1) == 0) continue
            copySlot(srcOff + field.offset, field.kind, field.elemKind, field.aux, dstOff + field.offset)
        }
    }

    private fun copyRowRef(shapeId: Int, srcRow: Int): Int {
        val shape = shapes[shapeId - 1]
        val dstRow = builder.allocHeap(shape.rowSize, shape.alignment)
        copyRow(srcRow, shapeId, dstRow)
        return dstRow ushr 3
    }

    private fun copySlot(srcOff: Int, kind: SlotKind, elemKind: SlotKind, aux: Int, dstOff: Int) {
        if (kind.isScalar) {
            source.copyInto(builder.rawBuffer, dstOff, srcOff, srcOff + kind.fixedSize)
            return
        }
        when (kind) {
            SlotKind.FIXED_ARRAY -> {
                source.copyInto(builder.rawBuffer, dstOff, srcOff, srcOff + elemKind.fixedSize * aux)
            }

            SlotKind.STR -> builder.writeStr16(dstOff, Str16.read(source, srcOff))

            SlotKind.BYTES -> builder.writeBytes16(dstOff, readBytes16(source, srcOff))

            SlotKind.STRUCT -> copyRow(srcOff, aux, dstOff)

            SlotKind.ANY -> copyAny(srcOff, dstOff)

            SlotKind.REF, SlotKind.UNION, SlotKind.ARRAY, SlotKind.MAP -> {
                copyReference(srcOff, kind, elemKind, aux, dstOff)
            }

            else -> Unit
        }
    }

    private fun copyReference(srcOff: Int, kind: SlotKind, elemKind: SlotKind, aux: Int, dstOff: Int) {
        if (kind == SlotKind.UNION) {
            val tag = LittleEndianOps.getI32(source, srcOff)
            val srcRow = heapOffset(srcOff + 4)
            if (tag <= 0 || srcRow == 0) return
            val variant = shapes[aux - 1].fields[tag - 1].aux
            builder.writeUnionSlot(dstOff, tag, copyRowRef(variant, srcRow))
            return
        }
        val src = heapOffset(srcOff)
        if (src == 0) return
        val ref = when (kind) {
            SlotKind.REF -> copyRowRef(aux, src)
            SlotKind.ARRAY -> copyArray(src, elemKind, aux)
            SlotKind.MAP -> copyMap(src, elemKind, aux)
            else -> error("Expected a heap reference, got $kind")
        }
        builder.putI32(dstOff, ref)
    }

    private fun copyArray(srcElem: Int, elemKind: SlotKind, shapeId: Int): Int {
        val len = LittleEndianOps.getI32(source, srcElem - StructSpec.ARR_SIZE_BYTES)
        val slot = slotSizeAlign(elemKind, SlotKind.NONE, shapeId, shapes)!!
        val (dstElem, ref) = builder.allocArray(len, slot.size, slot.align, len)
        if (elemKind.isScalar) {
            source.copyInto(builder.rawBuffer, dstElem, srcElem, srcElem + len * slot.size)
            return ref
        }
        for (i in 0 until len) {
            val offset = i * slot.size
            copySlot(srcElem + offset, elemKind, SlotKind.NONE, shapeId, dstElem + offset)
        }
        return ref
    }

    private fun copyMap(srcElem: Int, valueKind: SlotKind, shapeId: Int): Int {
        val len = LittleEndianOps.getI32(source, srcElem - StructSpec.ARR_SIZE_BYTES)
        val entry = mapEntryLayout(valueKind, shapeId, shapes)!!
        val (dstElem, ref) = builder.allocMap(len, entry.entrySize, entry.entryAlign, len)
        for (i in 0 until len) {
            val src = srcElem + i * entry.entrySize
            val dst = dstElem + i * entry.entrySize
            builder.writeStr16(dst, Str16.read(source, src))
            copySlot(src + entry.valOff, valueKind, SlotKind.NONE, shapeId, dst + entry.valOff)
        }
        return ref
    }

    private fun heapOffset(off: Int): Int = (LittleEndianOps.getU32(source, off) * 8L).toInt()
}
