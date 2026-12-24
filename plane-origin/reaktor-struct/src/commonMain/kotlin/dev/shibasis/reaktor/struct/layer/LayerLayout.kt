package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.VerifiedImage
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder

/** Preserve the original root for sparse numeric layers where a dictionary would cost more than raw edges. */
internal enum class LayerLayout(val width: Int, target: SlotKind) {
    Direct(8, SlotKind.U64),
    Compact(2, SlotKind.U16),
    Wide(4, SlotKind.U32);

    val shape = ShapeDef(
        name = if (width == 8) "LayerRoot" else "LayerRoot2",
        fields = buildList<FieldDef> {
            fun column(name: String, kind: SlotKind) {
                add(FieldDef(name, SlotKind.ARRAY, kind))
            }
            column("deadUnits", SlotKind.U64)
            if (width != 8) {
                column("external", SlotKind.U64)
                column("names", SlotKind.STR)
                column("paths", SlotKind.STR)
            }
            column("membership", SlotKind.U64)
            column("offsets", SlotKind.U32)
            column("symbols", SlotKind.U64)
            column("targets", target)
            column("units", SlotKind.U32)
        }.toMutableList(),
    ).also { it.finalizeLayout(listOf(it)) }

    private val template = BlockBuilder(
        if (width == 8) StructSpec.FEAT_CANONICAL_DIGEST
        else StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_STRING_INTERN_POOL,
    ).apply { addShape(shape) }.snapshotTemplate()

    fun builder(bytes: Int): BlockBuilder = BlockBuilder.fromTemplate(template, bytes)

    companion object {
        fun of(image: VerifiedImage): LayerLayout? = entries.firstOrNull { image.hasRootShape(it.shape) }
    }
}

internal class LayerColumn(private val offset: Int, val length: Int) {
    fun readShort(image: VerifiedImage, index: Int): Int = image.readU16(offset + index * 2)

    fun readInt(image: VerifiedImage, index: Int): Int = image.readI32(offset + index * 4)

    fun readLong(image: VerifiedImage, index: Int): Long = image.readI64(offset + index * 8)

    fun stringLength(image: VerifiedImage, index: Int): Int = image.readI32(offset + index * 16)

    fun readString(image: VerifiedImage, index: Int): String = image.readStr16(offset + index * 16)
}
