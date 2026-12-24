@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.struct.serialization

import dev.shibasis.reaktor.struct.Tag
import dev.shibasis.reaktor.struct.dynamic.DynField
import dev.shibasis.reaktor.struct.dynamic.StructBuilder
import dev.shibasis.reaktor.struct.schema.fieldKey
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind

/** Validate the whole descriptor, including fields omitted because their values equal the default. */
internal class FieldKeys(private val descriptor: SerialDescriptor) {
    private val indices = 0 until descriptor.elementsCount
    private val tags = indices.map { descriptor.getElementAnnotations(it).filterIsInstance<Tag>().singleOrNull() }
    val tagged = tags.any { it != null }
    val names = indices.map { index ->
        if (tagged) {
            fieldKey(requireNotNull(tags[index]) { "Each field of a tagged record needs a tag" }.value)
        } else {
            descriptor.getElementName(index)
        }
    }

    init {
        require(names.distinct().size == names.size) { "Duplicate wire field" }
    }

    fun optional(index: Int): Boolean =
        descriptor.getElementDescriptor(index).isNullable || (tagged && descriptor.isElementOptional(index))

    /** Even a null value must reserve its layout, including the shapes of nested rows. */
    fun prototype(index: Int, depth: Int = 0): DynField {
        val desc = descriptor.getElementDescriptor(index)
        val name = names[index]
        val optional = optional(index)
        val scalar = descriptorToScalarKind(desc)
        if (scalar != null) return DynField.Primitive(name, scalar, null, optional)
        return when (desc.kind) {
            StructureKind.LIST -> {
                val element = desc.getElementDescriptor(0)
                val kind = descriptorToScalarKind(element)
                if (kind == null) DynField.RowArray(name, nested(element, depth), emptyList(), optional, optional)
                else DynField.ScalarArray(name, kind, emptyList(), optional, optional)
            }
            StructureKind.MAP -> {
                require(desc.getElementDescriptor(0).kind == PrimitiveKind.STRING)
                val kind = requireNotNull(descriptorToScalarKind(desc.getElementDescriptor(1)))
                DynField.StrMap(name, kind, emptyList(), optional, optional)
            }
            else -> DynField.Row(name, nested(desc, depth), optional, optional)
        }
    }

    private fun nested(desc: SerialDescriptor, depth: Int): StructBuilder {
        require(depth < 64 && (desc.kind == StructureKind.CLASS || desc.kind == StructureKind.OBJECT))
        val keys = FieldKeys(desc)
        return StructBuilder(desc.serialName.removeSuffix("?").substringAfterLast('.')).apply {
            for (index in keys.order()) entries.add(keys.prototype(index, depth + 1))
        }
    }

    fun order(): List<Int> = if (tagged) indices.sortedBy { names[it] } else indices.toList()
}

internal fun DynField.asOptional(): DynField = when (this) {
    is DynField.Primitive -> copy(optional = true)
    is DynField.Row -> copy(optional = true)
    is DynField.RowArray -> copy(optional = true)
    is DynField.ScalarArray -> copy(optional = true)
    is DynField.StrMap -> copy(optional = true)
}
