package dev.shibasis.reaktor.struct.schema

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.ByteArrayBuilder
import dev.shibasis.reaktor.struct.memory.alignToPow2
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

object CanonicalShapes {
    fun encodeDescription(shapes: List<ShapeDef>, rootShapeId: Int): ByteArray {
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
                val usesShape = usesShape(f)
                if (usesShape && f.aux in 1..shapes.size) assign(f.aux)
            }
            idx++
        }

        val out = ByteArrayBuilder(128)
        out.appendBytes(StructSpec.SHAPE_DESC_MAGIC)
        out.appendU16(order.size)
        for (sid in order) {
            val s = shapes[sid - 1]
            val nameBytes = s.name.encodeToByteArray()
            out.appendU16(nameBytes.size)
            out.appendBytes(nameBytes)
            out.appendI32(s.rowSize)
            out.appendU8(alignToPow2(s.alignment))
            out.appendU8(s.flags)
            out.appendU16(s.optionalCount)
            out.appendI32(s.presenceOffset)
            out.appendU16(s.fields.size)
            for (f in s.fields) {
                val fn = f.name.encodeToByteArray()
                out.appendU16(fn.size)
                out.appendBytes(fn)
                out.appendU8(f.kind.code)
                out.appendU8(f.elemKind.code)
                out.appendI32(f.offset)
                val usesShape = usesShape(f)
                out.appendU16(if (usesShape) (idToNum[f.aux] ?: f.aux) else f.aux)
                out.appendU16(f.presence)
            }
        }
        return out.toByteArray()
    }

    internal fun usesShape(field: FieldDef): Boolean = when (field.kind) {
        SlotKind.ARRAY, SlotKind.MAP -> isShapeKind(field.elemKind)
        else -> isShapeKind(field.kind)
    }

    private fun isShapeKind(kind: SlotKind): Boolean =
        kind == SlotKind.STRUCT || kind == SlotKind.REF || kind == SlotKind.UNION

    fun fingerprint(shapes: List<ShapeDef>, rootShapeId: Int): Long =
        Sha256.u64Le(encodeDescription(shapes, rootShapeId))

    internal fun fingerprintsMatch(shapes: List<ShapeDef>): Boolean {
        var budget = MAX_FINGERPRINT_DESCRIPTION_BUDGET
        for (id in 1..shapes.size) {
            budget -= descriptionCost(shapes, id, budget)
            if (budget < 0L || shapes[id - 1].fingerprint != fingerprint(shapes, id)) return false
        }
        return true
    }

    private fun descriptionCost(shapes: List<ShapeDef>, root: Int, budget: Long): Long {
        val seen = HashSet<Int>()
        val queue = ArrayList<Int>()
        seen.add(root)
        queue.add(root)
        var cost = 0L
        var index = 0
        while (index < queue.size) {
            val shape = shapes[queue[index++] - 1]
            cost += 32L + shape.name.length * 4L
            if (cost > budget) return budget + 1L
            for (field in shape.fields) {
                cost += 16L + field.name.length * 4L
                if (cost > budget) return budget + 1L
                if (usesShape(field) && field.aux in 1..shapes.size && seen.add(field.aux)) {
                    queue.add(field.aux)
                }
            }
        }
        return cost
    }

    private const val MAX_FINGERPRINT_DESCRIPTION_BUDGET = 32L * 1024L * 1024L
}
