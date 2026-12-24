package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.Str16
import dev.shibasis.reaktor.struct.memory.readBytes16
import dev.shibasis.reaktor.struct.schema.RsError
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.mapEntryLayout
import dev.shibasis.reaktor.struct.schema.slotSizeAlign
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

object BlockCompactor {
    fun compact(src: ByteArray): Pair<ByteArray?, RsError> {
        val err = BlockVerifier.verify(src)
        if (!err.ok) return null to err
        val features = LittleEndianOps.getI32(src, StructSpec.HDR_OFF_FEATURES)
        val (shapes, _) = BlockVerifier.parseShapes(src)
        val builder = BlockBuilder(features, src.size)
        for (shape in shapes) builder.addShape(shape.copy(fields = shape.fields.map { it.copy() }.toMutableList()))
        builder.writeShapeTable()
        Compaction(src, shapes, builder).copyRoot()
        return builder.finish() to RsError.OK
    }
}

private class Compaction(
    private val src: ByteArray,
    private val shapes: List<ShapeDef>,
    private val builder: BlockBuilder,
) {
    fun copyRoot() {
        val root = StructSpec.HDR_OFF_ROOT_ANY
        val kind = SlotKind.fromCode(src[root].toInt() and 0xFF)!!
        val elemKind = SlotKind.fromCode(src[root + 1].toInt() and 0xFF)!!
        val shapeId = LittleEndianOps.getU16(src, root + 2)
        val refOff = root + 8
        when (kind) {
            SlotKind.ARRAY -> builder.setRootArray(elemKind, shapeId, copyArray(elemKind, shapeId, refOff))
            SlotKind.REF -> builder.setRootRef(shapeId, copyRef(shapeId, refOff))
            SlotKind.MAP -> builder.setRootMap(elemKind, shapeId, copyMap(elemKind, shapeId, refOff))
            else -> src.copyInto(builder.rawBuffer, root, root, root + 16)
        }
    }

    private fun copySlot(kind: SlotKind, elemKind: SlotKind, aux: Int, srcOff: Int, dstOff: Int) {
        if (kind.isScalar) {
            src.copyInto(builder.rawBuffer, dstOff, srcOff, srcOff + kind.fixedSize)
            return
        }

        when (kind) {
            SlotKind.FIXED_ARRAY -> src.copyInto(builder.rawBuffer, dstOff, srcOff, srcOff + elemKind.fixedSize * aux)
            SlotKind.STR -> builder.writeStr16(dstOff, Str16.read(src, srcOff))
            SlotKind.BYTES -> builder.writeBytes16(dstOff, readBytes16(src, srcOff))
            SlotKind.STRUCT -> copyRow(aux, srcOff, dstOff)
            SlotKind.REF -> builder.putI32(dstOff, copyRef(aux, srcOff))
            SlotKind.ARRAY -> builder.putI32(dstOff, copyArray(elemKind, aux, srcOff))
            SlotKind.MAP -> builder.putI32(dstOff, copyMap(elemKind, aux, srcOff))
            else -> Unit
        }
    }

    private fun copyRow(shapeId: Int, srcOff: Int, dstOff: Int) {
        val shape = shapes[shapeId - 1]
        val presenceBytes = (shape.optionalCount + 7) ushr 3
        val srcPresence = srcOff + shape.presenceOffset
        if (presenceBytes > 0) {
            src.copyInto(builder.rawBuffer, dstOff + shape.presenceOffset, srcPresence, srcPresence + presenceBytes)
        }
        for (field in shape.fields) {
            val bit = (field.presence and 0x7FFF) - 1
            if (bit >= 0 && (src[srcPresence + (bit ushr 3)].toInt() ushr (bit and 7) and 1) == 0) continue
            copySlot(field.kind, field.elemKind, field.aux, srcOff + field.offset, dstOff + field.offset)
        }
    }

    private fun copyRef(shapeId: Int, refOff: Int): Int {
        val source = heapOffset(refOff)
        val shape = shapes[shapeId - 1]
        val dest = builder.allocHeap(shape.rowSize, shape.alignment)
        copyRow(shapeId, source, dest)
        return dest ushr 3
    }

    private fun copyArray(elemKind: SlotKind, shapeId: Int, refOff: Int): Int {
        val source = heapOffset(refOff)
        val length = arrayLength(source)
        val slot = slotSizeAlign(elemKind, SlotKind.NONE, shapeId, shapes)!!
        val (dest, ref) = builder.allocArray(length, slot.size, slot.align, length)
        if (elemKind.isScalar) {
            src.copyInto(builder.rawBuffer, dest, source, source + length * slot.size)
            return ref
        }
        for (index in 0 until length) {
            val offset = index * slot.size
            copySlot(elemKind, SlotKind.NONE, shapeId, source + offset, dest + offset)
        }
        return ref
    }

    private fun copyMap(valueKind: SlotKind, shapeId: Int, refOff: Int): Int {
        val source = heapOffset(refOff)
        val length = arrayLength(source)
        val entry = mapEntryLayout(valueKind, shapeId, shapes)!!
        val (dest, ref) = builder.allocArray(length, entry.entrySize, entry.entryAlign, length)
        for (index in 0 until length) {
            val sourceEntry = source + index * entry.entrySize
            val destEntry = dest + index * entry.entrySize
            builder.writeStr16(destEntry, Str16.read(src, sourceEntry))
            copySlot(valueKind, SlotKind.NONE, shapeId, sourceEntry + entry.valOff, destEntry + entry.valOff)
        }
        return ref
    }

    private fun arrayLength(elem0: Int): Int =
        LittleEndianOps.getI32(src, elem0 - StructSpec.ARR_SIZE_BYTES + StructSpec.ARR_OFF_LENGTH)

    private fun heapOffset(refOff: Int): Int = (LittleEndianOps.getU32(src, refOff) * 8L).toInt()
}
