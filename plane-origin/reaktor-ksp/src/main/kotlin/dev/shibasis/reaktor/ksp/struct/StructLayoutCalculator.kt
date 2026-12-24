package dev.shibasis.reaktor.ksp.struct

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

internal data class LayoutField(
    val name: String,
    val kind: KspSlotKind,
    val elemKind: KspSlotKind = KspSlotKind.NONE,
    var offset: Int = 0,
    val aux: Int = 0,
    val presence: Int = 0,
)

internal data class ComputedShape(
    val name: String,
    var rowSize: Int = 0,
    var alignment: Int = 1,
    var flags: Int = 0,
    var optionalCount: Int = 0,
    var presenceOffset: Int = 0,
    var fingerprint: Long = 0L,
    val fields: MutableList<LayoutField> = mutableListOf(),
    val gpuAlign: Int = 0,
) {
    fun fieldOffset(name: String): Int =
        fields.firstOrNull { it.name == name }?.offset
            ?: throw IllegalArgumentException("Field '$name' not found in shape '${this.name}'")
}

internal object StructLayoutCalculator {

    fun finalizeLayout(shape: ComputedShape, allShapes: List<ComputedShape>) {
        var maxAlign = maxOf(1, shape.alignment)
        var hasHeapRefs = false
        var optCount = 0

        data class Indexed(val idx: Int, val size: Int, val align: Int)
        val order = ArrayList<Indexed>(shape.fields.size)

        for (i in shape.fields.indices) {
            val f = shape.fields[i]
            val (sz, al) = slotSizeAlign(f.kind, f.aux, allShapes)
            if (al > maxAlign) maxAlign = al
            if (f.kind == KspSlotKind.STR || f.kind == KspSlotKind.BYTES ||
                f.kind == KspSlotKind.REF || f.kind == KspSlotKind.ARRAY ||
                f.kind == KspSlotKind.MAP || f.kind == KspSlotKind.ANY
            ) {
                hasHeapRefs = true
            } else if (f.kind == KspSlotKind.STRUCT && f.aux in 1..allShapes.size) {
                if ((allShapes[f.aux - 1].flags and StructWireSpec.SFLAG_NO_HEAP_REFS) == 0) {
                    hasHeapRefs = true
                }
            }
            if ((f.presence and 0x7FFF) > 0) optCount++
            order.add(Indexed(i, sz, al))
        }

        order.sortWith(compareByDescending<Indexed> { it.align }.thenBy { it.idx })

        var cur = 0
        for (item in order) {
            cur = alignUp(cur, item.align)
            shape.fields[item.idx].offset = cur
            cur += item.size
        }

        shape.optionalCount = optCount
        if (optCount > 0) {
            shape.presenceOffset = cur
            cur += (optCount + 7) ushr 3
        } else {
            shape.presenceOffset = 0
        }

        val wireAlign = if (shape.gpuAlign > 0) {
            maxOf(maxAlign, minOf(shape.gpuAlign, 64))
        } else {
            maxAlign
        }
        val strideAlign = if (shape.gpuAlign > 0) maxOf(wireAlign, shape.gpuAlign) else wireAlign
        shape.alignment = wireAlign
        shape.rowSize = alignUp(maxOf(1, cur), strideAlign)
        shape.flags = if (!hasHeapRefs) {
            shape.flags or StructWireSpec.SFLAG_NO_HEAP_REFS
        } else {
            shape.flags and StructWireSpec.SFLAG_NO_HEAP_REFS.inv()
        }

        shape.fields.sortWith { a, b -> compareUnsignedUtf8(a.name, b.name) }
    }

    fun computeFingerprint(allShapes: List<ComputedShape>, rootShapeId: Int): Long {
        val desc = encodeCanonicalDescription(allShapes, rootShapeId)
        val digest = MessageDigest.getInstance("SHA-256").digest(desc)
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((digest[i].toLong() and 0xFFL) shl (i * 8))
        }
        return v
    }

    fun hexU64(v: Long): String = "0x" + v.toULong().toString(16).padStart(16, '0')

    private fun encodeCanonicalDescription(shapes: List<ComputedShape>, rootShapeId: Int): ByteArray {
        val idToNum = HashMap<Int, Int>()
        val order = ArrayList<Int>()
        fun assign(sid: Int): Int = idToNum.getOrPut(sid) {
            val num = order.size + 1
            order.add(sid)
            num
        }

        assign(rootShapeId)
        var idx = 0
        while (idx < order.size) {
            val s = shapes[order[idx] - 1]
            for (f in s.fields) {
                val usesShape = f.kind == KspSlotKind.STRUCT || f.kind == KspSlotKind.REF || f.kind == KspSlotKind.UNION ||
                    ((f.kind == KspSlotKind.ARRAY || f.kind == KspSlotKind.MAP) &&
                        (f.elemKind == KspSlotKind.STRUCT || f.elemKind == KspSlotKind.REF || f.elemKind == KspSlotKind.UNION))
                if (usesShape && f.aux in 1..shapes.size) assign(f.aux)
            }
            idx++
        }

        val out = ByteArrayOutputStream(128)
        fun u8(v: Int) = out.write(v and 0xFF)
        fun u16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun i32(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }

        out.write(StructWireSpec.SHAPE_DESC_MAGIC)
        u16(order.size)
        for (sid in order) {
            val s = shapes[sid - 1]
            val nameBytes = s.name.encodeToByteArray()
            u16(nameBytes.size)
            out.write(nameBytes)
            i32(s.rowSize)
            u8(alignToPow2(s.alignment))
            u8(s.flags)
            u16(s.optionalCount)
            i32(s.presenceOffset)
            u16(s.fields.size)
            for (f in s.fields) {
                val fn = f.name.encodeToByteArray()
                u16(fn.size)
                out.write(fn)
                u8(f.kind.code)
                u8(f.elemKind.code)
                i32(f.offset)
                val usesShape = f.kind == KspSlotKind.STRUCT || f.kind == KspSlotKind.REF || f.kind == KspSlotKind.UNION ||
                    ((f.kind == KspSlotKind.ARRAY || f.kind == KspSlotKind.MAP) &&
                        (f.elemKind == KspSlotKind.STRUCT || f.elemKind == KspSlotKind.REF || f.elemKind == KspSlotKind.UNION))
                u16(if (usesShape) (idToNum[f.aux] ?: f.aux) else f.aux)
                u16(f.presence)
            }
        }
        return out.toByteArray()
    }

    private fun slotSizeAlign(kind: KspSlotKind, aux: Int, shapes: List<ComputedShape>): Pair<Int, Int> = when (kind) {
        KspSlotKind.BOOL, KspSlotKind.I8, KspSlotKind.U8 -> 1 to 1
        KspSlotKind.I16, KspSlotKind.U16 -> 2 to 2
        KspSlotKind.I32, KspSlotKind.U32, KspSlotKind.F32,
        KspSlotKind.REF, KspSlotKind.ARRAY, KspSlotKind.MAP -> 4 to 4
        KspSlotKind.I64, KspSlotKind.U64, KspSlotKind.F64 -> 8 to 8
        KspSlotKind.STR, KspSlotKind.BYTES, KspSlotKind.ANY -> 16 to 8
        KspSlotKind.STRUCT -> {
            val s = shapes[aux - 1]
            s.rowSize to s.alignment
        }
        else -> error("Unsupported slot kind: $kind")
    }

    private fun alignUp(v: Int, a: Int): Int = (v + (a - 1)) and (a - 1).inv()

    private fun alignToPow2(a: Int): Int {
        var p = 0
        while ((1 shl p) < a && p < 6) p++
        return p
    }

    private fun compareUnsignedUtf8(a: String, b: String): Int {
        val ba = a.encodeToByteArray()
        val bb = b.encodeToByteArray()
        val n = minOf(ba.size, bb.size)
        for (i in 0 until n) {
            val d = (ba[i].toInt() and 0xFF) - (bb[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return ba.size - bb.size
    }
}
