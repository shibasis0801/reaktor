package dev.shibasis.reaktor.struct.schema

import dev.shibasis.reaktor.struct.memory.alignUpInt
import dev.shibasis.reaktor.struct.memory.compareUnsignedUtf8
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

data class RsError(
    val code: RsStatus = RsStatus.OK,
    val byteOffset: Long = 0L,
    val fieldName: String = "",
    val message: String = "",
) {
    val ok: Boolean get() = code == RsStatus.OK
    companion object {
        val OK = RsError()
    }
}

data class RsLimits(
    val maxBytes: Long = 256L * 1024L * 1024L,
    val maxShapes: Int = StructSpec.MAX_SHAPES,
    val maxDepth: Int = 64,
)

data class FieldDef(
    val name: String,
    val kind: SlotKind,
    val elemKind: SlotKind = SlotKind.NONE,
    var offset: Int = 0,
    val aux: Int = 0,
    val presence: Int = 0,
)

internal val FieldDef.referencesShape: Boolean
    get() = when (kind) {
        SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION -> true

        SlotKind.ARRAY, SlotKind.MAP -> when (elemKind) {
            SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION -> true
            else -> false
        }

        else -> false
    }

private fun FieldDef.hasHeapReferences(shapes: List<ShapeDef>): Boolean = when (kind) {
    SlotKind.STR, SlotKind.BYTES, SlotKind.REF, SlotKind.ARRAY, SlotKind.MAP, SlotKind.ANY, SlotKind.UNION -> true
    SlotKind.STRUCT -> aux in 1..shapes.size && (shapes[aux - 1].flags and StructSpec.SFLAG_NO_HEAP_REFS) == 0
    else -> false
}

data class ShapeDef(
    val name: String,
    var rowSize: Int = 0,
    var alignment: Int = 1,
    var flags: Int = 0,
    var optionalCount: Int = 0,
    var presenceOffset: Int = 0,
    var fingerprint: Long = 0L,
    var fields: MutableList<FieldDef> = mutableListOf(),
) {
    internal val isUnion: Boolean get() = (flags and StructSpec.SFLAG_UNION) != 0

    fun finalizeLayout(allShapes: List<ShapeDef>) {
        validateDeclaration()
        if (isUnion) {
            finalizeUnionLayout()
            return
        }
        var maxAlign = maxOf(1, alignment)
        var hasHeapRefs = false
        var optCount = 0

        data class Indexed(val idx: Int, val size: Int, val align: Int)
        val order = ArrayList<Indexed>(fields.size)

        for (i in fields.indices) {
            val f = fields[i]
            val sa = slotSizeAlign(f.kind, f.elemKind, f.aux, allShapes)
                ?: error("Invalid field layout for ${f.name}")
            if (sa.align > maxAlign) maxAlign = sa.align
            hasHeapRefs = hasHeapRefs || f.hasHeapReferences(allShapes)
            if ((f.presence and 0x7FFF) > 0) optCount++
            order.add(Indexed(i, sa.size, sa.align))
        }

        order.sortWith(compareByDescending<Indexed> { it.align }.thenBy { it.idx })

        var cur = 0
        for (item in order) {
            require(cur <= Int.MAX_VALUE - (item.align - 1) - item.size)
            cur = alignUpInt(cur, item.align)
            fields[item.idx].offset = cur
            cur += item.size
        }

        require(cur <= Int.MAX_VALUE - ((optCount + 7) ushr 3) - (maxAlign - 1))
        optionalCount = optCount
        if (optCount > 0) {
            presenceOffset = cur
            cur += (optCount + 7) ushr 3
        } else {
            presenceOffset = 0
        }

        alignment = maxAlign
        rowSize = alignUpInt(maxOf(1, cur), maxAlign)
        flags = if (!hasHeapRefs) {
            flags or StructSpec.SFLAG_NO_HEAP_REFS
        } else {
            flags and StructSpec.SFLAG_NO_HEAP_REFS.inv()
        }

        fields.sortWith { a, b -> compareUnsignedUtf8(a.name, b.name) }
    }

    private fun finalizeUnionLayout() {
        for (field in fields) field.offset = 0
        fields.sortWith { a, b -> compareUnsignedUtf8(a.name, b.name) }
        optionalCount = 0
        presenceOffset = 0
        alignment = 4
        rowSize = 8
        flags = flags and StructSpec.SFLAG_NO_HEAP_REFS.inv()
    }

    fun fieldOffset(name: String): Int =
        fields.firstOrNull { it.name == name }?.offset
            ?: throw IllegalArgumentException("Field '$name' not found in shape '${this.name}'")
}

internal data class SizeAlign(val size: Int, val align: Int)
internal data class MapEntryLayout(val valOff: Int, val entrySize: Int, val entryAlign: Int)

internal fun validArrayOrMapElem(ek: SlotKind): Boolean = (ek.code in 1..15) || ek.code == 19 || ek.code == 20

internal fun slotSizeAlign(kind: SlotKind, elemKind: SlotKind, aux: Int, shapes: List<ShapeDef>): SizeAlign? =
    when (kind) {
        SlotKind.BOOL, SlotKind.I8, SlotKind.U8 -> SizeAlign(1, 1)

        SlotKind.I16, SlotKind.U16 -> SizeAlign(2, 2)

        SlotKind.I32, SlotKind.U32, SlotKind.F32,
        SlotKind.REF, SlotKind.ARRAY, SlotKind.MAP -> SizeAlign(4, 4)

        SlotKind.I64, SlotKind.U64, SlotKind.F64 -> SizeAlign(8, 8)

        SlotKind.STR, SlotKind.BYTES, SlotKind.ANY -> SizeAlign(16, 8)

        SlotKind.UNION -> if (shapes.getOrNull(aux - 1)?.isUnion == true) SizeAlign(8, 4) else null

        SlotKind.STRUCT -> shapes.getOrNull(aux - 1)?.inlineLayout()

        SlotKind.FIXED_ARRAY -> fixedArrayLayout(elemKind, aux)

        else -> null
    }

private fun ShapeDef.inlineLayout(): SizeAlign? =
    if (rowSize > 0 && alignment > 0) SizeAlign(rowSize, alignment) else null

private fun fixedArrayLayout(elemKind: SlotKind, count: Int): SizeAlign? {
    if (!elemKind.isScalar || count <= 0) return null
    val size = elemKind.fixedSize.toLong() * count
    if (size > Int.MAX_VALUE) return null
    return SizeAlign(size.toInt(), elemKind.fixedAlign)
}

internal fun mapEntryLayout(valKind: SlotKind, valShapeId: Int, shapes: List<ShapeDef>): MapEntryLayout? {
    val vsa = slotSizeAlign(valKind, SlotKind.NONE, valShapeId, shapes) ?: return null
    val valOff = alignUpInt(16, vsa.align)
    val ea = maxOf(8, vsa.align)
    if (vsa.size > Int.MAX_VALUE - valOff - (ea - 1)) return null
    val es = alignUpInt(valOff + vsa.size, ea)
    return MapEntryLayout(valOff, es, ea)
}
