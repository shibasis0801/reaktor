package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.slotSizeAlign
import dev.shibasis.reaktor.struct.schema.validArrayOrMapElem
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

/** Compiles the declared fields into occupied spans and padding ranges once per shape. */
internal class RowLayout(val fieldSizes: IntArray, val padding: IntArray, val needsVerification: Boolean) {
    companion object {
        fun compile(shape: ShapeDef, shapes: List<ShapeDef>): RowLayout {
            if (isUnion(shape)) return union(shape, shapes)
            val spans = ArrayList<IntRange>(shape.fields.size + 1)
            presenceSpan(shape)?.let(spans::add)
            val optional = BooleanArray(shape.optionalCount)
            var needsVerification = optional.isNotEmpty()
            val sizes = IntArray(shape.fields.size)
            for ((index, field) in shape.fields.withIndex()) {
                val size = fieldSize(field, shape, shapes)
                sizes[index] = size
                spans.add(field.offset until field.offset + size)
                registerOptional(field, optional)
                if (!field.kind.isScalar || field.kind == SlotKind.BOOL) needsVerification = true
            }
            if (!optional.all { it }) invalid()
            val padding = padding(spans, shape.rowSize)
            return RowLayout(sizes, padding, needsVerification || padding.isNotEmpty())
        }

        private fun union(shape: ShapeDef, shapes: List<ShapeDef>): RowLayout {
            if (shape.rowSize != 8 || shape.alignment != 4) invalid()
            if (shape.optionalCount != 0 || shape.fields.isEmpty()) invalid()
            for (field in shape.fields) {
                if (field.kind != SlotKind.REF || field.elemKind != SlotKind.NONE) invalid()
                if (field.offset != 0 || field.presence != 0 || !pointsTo(field.aux, SlotKind.REF, shapes)) invalid()
            }
            return RowLayout(IntArray(0), IntArray(0), true)
        }

        private fun presenceSpan(shape: ShapeDef): IntRange? {
            if (shape.optionalCount == 0) return null
            val width = (shape.optionalCount + 7) ushr 3
            if (shape.presenceOffset !in 0..shape.rowSize - width) invalid()
            return shape.presenceOffset until shape.presenceOffset + width
        }

        private fun fieldSize(field: FieldDef, shape: ShapeDef, shapes: List<ShapeDef>): Int {
            val target = when (field.kind) {
                SlotKind.ARRAY, SlotKind.MAP -> field.elemKind.also { if (!validArrayOrMapElem(it)) invalid() }
                else -> field.kind
            }
            if (!pointsTo(field.aux, target, shapes)) invalid()
            val span = slotSizeAlign(field.kind, field.elemKind, field.aux, shapes) ?: invalid()
            if (span.align > shape.alignment || field.offset !in 0..shape.rowSize - span.size ||
                field.offset % span.align != 0
            ) {
                invalid()
            }
            return span.size
        }

        private fun pointsTo(id: Int, kind: SlotKind, shapes: List<ShapeDef>): Boolean = when (kind) {
            SlotKind.REF, SlotKind.STRUCT, SlotKind.UNION ->
                id in 1..shapes.size && isUnion(shapes[id - 1]) == (kind == SlotKind.UNION)

            else -> true
        }

        private fun registerOptional(field: FieldDef, optional: BooleanArray) {
            val index = (field.presence and 0x7fff) - 1
            if (index < 0) return
            if (index !in optional.indices || optional[index]) invalid()
            optional[index] = true
        }

        private fun padding(spans: MutableList<IntRange>, rowSize: Int): IntArray {
            spans.sortBy { it.first }
            val gaps = ArrayList<Int>()
            var covered = 0
            for (span in spans) {
                if (span.first < covered) invalid()
                if (covered < span.first) {
                    gaps.add(covered)
                    gaps.add(span.first - covered)
                }
                covered = span.last + 1
            }
            if (covered < rowSize) {
                gaps.add(covered)
                gaps.add(rowSize - covered)
            }
            return gaps.toIntArray()
        }

        private fun isUnion(shape: ShapeDef): Boolean = shape.flags and StructSpec.SFLAG_UNION != 0

        private fun invalid(): Nothing =
            rejectWire(RsStatus.ERR_INVALID_SHAPE, StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong())
    }
}
