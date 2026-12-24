@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.struct.serialization

import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.Struct
import dev.shibasis.reaktor.struct.Tag
import dev.shibasis.reaktor.struct.dynamic.BlockDocument
import dev.shibasis.reaktor.struct.dynamic.DynField
import dev.shibasis.reaktor.struct.dynamic.StructBuilder
import dev.shibasis.reaktor.struct.dynamic.StructValue
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.DigestCheck
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule

/**
 * `kotlinx.serialization.BinaryFormat` bridge encoding/decoding any third-party `@Serializable`
 * type directly into verified Rev 4.1 `RKSTRUCT` blocks without requiring `: Struct`.
 *
 * Interoperates seamlessly with `Struct.open(bytes)` and cross-language readers.
 */
class ReaktorStructFormat(
    override val serializersModule: SerializersModule = EmptySerializersModule(),
    private val features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
    private val limits: RsLimits = RsLimits(),
    private val admission: Admission = Admission.REMOTE,
) : BinaryFormat {
    init {
        require((features and StructSpec.FEAT_KNOWN_MASK.inv()) == 0) {
            "Unsupported ReaktorStructFormat feature bits: 0x${features.toUInt().toString(16)}"
        }
        require(limits.maxBytes >= StructSpec.HDR_SIZE_BYTES && limits.maxShapes >= 0 && limits.maxDepth >= 0) {
            "Invalid ReaktorStructFormat limits: $limits"
        }
    }

    override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray {
        val root = TreeCollector(serializersModule)
        serializer.serialize(root, value)
        val row = root.rootRow ?: error("ReaktorStructFormat expects a class/object root descriptor")
        val shapeName = serializer.descriptor.serialName.substringAfterLast('.')
        return Struct.build(shapeName, features) {
            emitRow(this, row)
        }.structBytes()
    }

    override fun <T> decodeFromByteArray(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T {
        val effectiveMaxDepth = minOf(limits.maxDepth, MAX_DECODE_DEPTH)
        val block = openVerifiedBlock(bytes, effectiveMaxDepth)
        return deserializer.deserialize(
            ValueDecoder(
                value = block.structRoot(),
                serializersModule = serializersModule,
                depth = 0,
                maxDepth = effectiveMaxDepth,
                openEmbedded = { embedded, remainingDepth -> openVerifiedBlock(embedded, remainingDepth).structRoot() },
            ),
        )
    }

    private fun openVerifiedBlock(bytes: ByteArray, remainingDepth: Int): BlockDocument {
        val remote = admission == Admission.REMOTE
        val effectiveLimits = limits.copy(maxDepth = minOf(limits.maxDepth, remainingDepth))
        return BlockDocument.openOwned(
            ownedBytes = bytes.copyOf(),
            verify = true,
            limits = effectiveLimits,
            digest = if (remote) DigestCheck.REQUIRED else DigestCheck.IF_PRESENT,
            requireExactLength = true,
            verifyFingerprints = remote,
        )
    }

    private fun emitRow(builder: StructBuilder, row: CollectedRow) {
        for (index in row.keys.order()) {
            val name = row.keys.names[index]
            val value = row.fields[name]
            if (value != null) {
                emitValue(builder, name, value)
                if (row.keys.tagged && row.keys.optional(index)) {
                    builder.entries[builder.entries.lastIndex] = builder.entries.last().asOptional()
                }
            } else if (row.keys.tagged) {
                require(row.keys.optional(index)) { "Missing required field $name" }
                builder.entries.add(row.keys.prototype(index))
            }
        }
    }

    private fun emitValue(builder: StructBuilder, name: String, value: Any) {
        when (value) {
            is Boolean -> builder.bool(name, value)
            is Byte -> builder.i8(name, value)
            is Short -> builder.i16(name, value)
            is Int -> builder.i32(name, value)
            is Long -> builder.i64(name, value)
            is Float -> builder.f32(name, value)
            is Double -> builder.f64(name, value)
            is String -> builder.str(name, value)
            is ByteArray -> builder.bytes(name, value)
            else -> emitComposite(builder, name, value)
        }
    }

    private fun emitComposite(builder: StructBuilder, name: String, value: Any) {
        when (value) {
            is CollectedRow -> builder.row(name, value.shapeName) { emitRow(this, value) }

            is CollectedList -> emitList(builder, name, value)

            is CollectedMap -> emitMapField(builder, name, value)

            else -> throw IllegalArgumentException(
                "ReaktorStructFormat does not support field '$name' of type ${value::class.simpleName}",
            )
        }
    }

    private fun emitList(builder: StructBuilder, name: String, list: CollectedList) {
        val elemDesc = list.elementDescriptor
        val scalarKind = descriptorToScalarKind(elemDesc)
        if (scalarKind != null) {
            val nonNullValues = list.items.mapIndexed { idx, item ->
                requireNotNull(item) { "ReaktorStructFormat does not support null element at $name[$idx]" }
            }
            builder.entries.add(DynField.ScalarArray(name, scalarKind, nonNullValues))
            return
        }
        if (elemDesc.kind is StructureKind.CLASS || elemDesc.kind is StructureKind.OBJECT) {
            val elemShapeName = elemDesc.serialName.substringAfterLast('.')
            val rows = list.items.mapIndexed { idx, item ->
                val row = requireNotNull(item as? CollectedRow) {
                    "ReaktorStructFormat expected class row at $name[$idx]"
                }
                StructBuilder(elemShapeName).apply { emitRow(this, row) }
            }
            val prototype = rows.firstOrNull() ?: StructBuilder(elemShapeName).apply {
                emitPrototypeRow(this, elemDesc)
            }
            builder.entries.add(DynField.RowArray(name, prototype, rows))
            return
        }
        throw IllegalArgumentException(
            "ReaktorStructFormat does not support List element descriptor '${elemDesc.serialName}' " +
                "(${elemDesc.kind}) for field '$name'",
        )
    }

    private fun emitMapField(builder: StructBuilder, name: String, map: CollectedMap) {
        require(map.keyDescriptor.kind == PrimitiveKind.STRING) {
            "ReaktorStructFormat only supports String map keys, got " +
                "'${map.keyDescriptor.serialName}' for field '$name'"
        }
        val descriptor = map.valueDescriptor
        val valKind = requireNotNull(descriptorToScalarKind(descriptor)) {
            "ReaktorStructFormat does not support Map value descriptor '${descriptor.serialName}' " +
                "(${descriptor.kind}) for field '$name'"
        }
        val pairs = map.entries.map { (key, value) ->
            val nonNullValue = requireNotNull(value) {
                "ReaktorStructFormat does not support null map value for '$name[$key]'"
            }
            key to nonNullValue
        }
        builder.entries.add(DynField.StrMap(name, valKind, pairs))
    }

    private fun emitPrototypeRow(builder: StructBuilder, descriptor: SerialDescriptor) {
        val keys = FieldKeys(descriptor)
        for (i in keys.order()) {
            if (keys.tagged) {
                builder.entries.add(keys.prototype(i))
                continue
            }
            val fieldName = keys.names[i]
            val fieldDesc = descriptor.getElementDescriptor(i)
            val scalarKind = descriptorToScalarKind(fieldDesc)
            if (scalarKind != null) {
                val value = defaultForKind(scalarKind)
                builder.entries.add(DynField.Primitive(fieldName, scalarKind, value, optional = fieldDesc.isNullable))
            }
        }
    }

    companion object {
        private const val MAX_DECODE_DEPTH = 64

        val Default: ReaktorStructFormat = ReaktorStructFormat()
    }
}

internal fun descriptorToScalarKind(descriptor: SerialDescriptor): SlotKind? = when (descriptor.kind) {
    PrimitiveKind.BOOLEAN -> SlotKind.BOOL
    PrimitiveKind.BYTE -> SlotKind.I8
    PrimitiveKind.SHORT -> SlotKind.I16
    PrimitiveKind.INT, SerialKind.ENUM -> SlotKind.I32
    PrimitiveKind.LONG -> SlotKind.I64
    PrimitiveKind.FLOAT -> SlotKind.F32
    PrimitiveKind.DOUBLE -> SlotKind.F64
    PrimitiveKind.CHAR, PrimitiveKind.STRING -> SlotKind.STR
    else -> null
}

private fun defaultForKind(kind: SlotKind): Any = when (kind) {
    SlotKind.BOOL -> false
    SlotKind.I8 -> 0.toByte()
    SlotKind.I16 -> 0.toShort()
    SlotKind.I32 -> 0
    SlotKind.I64 -> 0L
    SlotKind.F32 -> 0f
    SlotKind.F64 -> 0.0
    SlotKind.STR -> ""
    SlotKind.BYTES -> ByteArray(0)
    else -> 0
}

private sealed interface CollectorFrame

private class CollectedRow(
    val shapeName: String,
    val keys: FieldKeys,
    val fields: LinkedHashMap<String, Any?> = LinkedHashMap(),
) : CollectorFrame {
    var pendingKey: String? = null
}

private class CollectedList(
    val elementDescriptor: SerialDescriptor,
    val items: ArrayList<Any?> = ArrayList(),
) : CollectorFrame

private class CollectedMap(
    val keyDescriptor: SerialDescriptor,
    val valueDescriptor: SerialDescriptor,
    val entries: ArrayList<Pair<String, Any?>> = ArrayList(),
) : CollectorFrame {
    var expectingKey: Boolean = true
    var pendingKey: String? = null
}

private class TreeCollector(
    override val serializersModule: SerializersModule = EmptySerializersModule(),
) : AbstractEncoder() {
    var rootRow: CollectedRow? = null
    private val stack = ArrayDeque<CollectorFrame>()

    private fun pushVal(v: Any?) {
        when (val top = stack.lastOrNull()) {
            is CollectedRow -> {
                val key = top.pendingKey
                    ?: throw IllegalStateException("Missing field name while encoding row '${top.shapeName}'")
                top.fields[key] = v
                top.pendingKey = null
            }

            is CollectedList -> top.items.add(v)

            is CollectedMap -> {
                pushMapValue(top, v)
            }

            null -> Unit
        }
    }

    private fun pushMapValue(map: CollectedMap, value: Any?) {
        if (map.expectingKey) {
            map.pendingKey = requireNotNull(value as? String) {
                "ReaktorStructFormat only supports String map keys, got ${value?.let { it::class.simpleName }}"
            }
            map.expectingKey = false
        } else {
            val key = checkNotNull(map.pendingKey) { "Missing map key while encoding map value" }
            map.entries.add(key to value)
            map.pendingKey = null
            map.expectingKey = true
        }
    }

    override fun encodeElement(descriptor: SerialDescriptor, index: Int): Boolean {
        when (val top = stack.lastOrNull()) {
            is CollectedRow -> {
                if (descriptor.kind is StructureKind.CLASS || descriptor.kind is StructureKind.OBJECT) {
                    top.pendingKey = top.keys.names[index]
                }
            }

            is CollectedMap -> {
                top.expectingKey = (index % 2 == 0)
            }

            else -> Unit
        }
        return true
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        when (descriptor.kind) {
            StructureKind.LIST -> {
                val list = CollectedList(descriptor.getElementDescriptor(0))
                pushVal(list)
                stack.addLast(list)
            }

            StructureKind.MAP -> {
                val map = CollectedMap(
                    keyDescriptor = descriptor.getElementDescriptor(0),
                    valueDescriptor = descriptor.getElementDescriptor(1),
                )
                pushVal(map)
                stack.addLast(map)
            }

            else -> {
                val row = CollectedRow(descriptor.serialName.substringAfterLast('.'), FieldKeys(descriptor))
                if (rootRow == null) rootRow = row else pushVal(row)
                stack.addLast(row)
            }
        }
        return this
    }

    override fun endStructure(descriptor: SerialDescriptor) {
        if (stack.isNotEmpty()) stack.removeLast()
    }

    override fun encodeNull() = pushVal(null)
    override fun encodeBoolean(value: Boolean) = pushVal(value)
    override fun encodeByte(value: Byte) = pushVal(value)
    override fun encodeShort(value: Short) = pushVal(value)
    override fun encodeInt(value: Int) = pushVal(value)
    override fun encodeLong(value: Long) = pushVal(value)
    override fun encodeFloat(value: Float) = pushVal(value)
    override fun encodeDouble(value: Double) = pushVal(value)
    override fun encodeChar(value: Char) = pushVal(value.toString())
    override fun encodeString(value: String) = pushVal(value)
    override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) = pushVal(enumTags(enumDescriptor)[index])
}

private class ValueDecoder(
    private val value: StructValue,
    override val serializersModule: SerializersModule,
    private val depth: Int,
    private val maxDepth: Int,
    private val openEmbedded: (ByteArray, Int) -> StructValue,
) : AbstractDecoder() {
    private var keys: FieldKeys? = null
    private var idx = 0
    private var currentField: StructValue = value
    private var readingMapKey = false
    private var currentMapKey: String? = null
    private val mapEntries: List<Pair<String, StructValue>> by lazy {
        (value as? StructValue.Dict)?.mapEntries().orEmpty()
    }

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        return when (descriptor.kind) {
            StructureKind.LIST -> {
                if (idx < value.size) {
                    currentField = value[idx]
                    idx++
                } else {
                    CompositeDecoder.DECODE_DONE
                }
            }

            StructureKind.MAP -> {
                val entryIdx = idx / 2
                if (entryIdx < mapEntries.size) {
                    val (key, entryVal) = mapEntries[entryIdx]
                    if (idx % 2 == 0) {
                        readingMapKey = true
                        currentMapKey = key
                    } else {
                        readingMapKey = false
                        currentField = entryVal
                    }
                    idx++
                } else {
                    CompositeDecoder.DECODE_DONE
                }
            }

            else -> {
                val fields = keys ?: FieldKeys(descriptor).also { keys = it }
                while (idx < descriptor.elementsCount) {
                    val name = fields.names[idx]
                    val curIdx = idx++
                    val nullable = descriptor.getElementDescriptor(curIdx).isNullable
                    if (value.has(name) || (fields.tagged && nullable && name in value.keys)) {
                        currentField = value[name]
                        return curIdx
                    }
                }
                CompositeDecoder.DECODE_DONE
            }
        }
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        if (currentField === value) {
            return ValueDecoder(value, serializersModule, depth, maxDepth, openEmbedded)
        }
        val nextDepth = depth + 1
        require(nextDepth <= maxDepth) { "Maximum struct nesting depth ($maxDepth) exceeded" }
        val target = if (currentField is StructValue.InlineOrHeapBytes) {
            openEmbedded(currentField.asBytes(), maxDepth - nextDepth)
        } else {
            currentField
        }
        return ValueDecoder(target, serializersModule, nextDepth, maxDepth, openEmbedded)
    }

    override fun decodeNotNullMark(): Boolean = readingMapKey || !currentField.isNull
    override fun decodeBoolean(): Boolean = currentField.asBoolean()
    override fun decodeByte(): Byte = currentField.asInt().toByte()
    override fun decodeShort(): Short = currentField.asInt().toShort()
    override fun decodeInt(): Int = currentField.asInt()
    override fun decodeLong(): Long = currentField.asLong()
    override fun decodeFloat(): Float = currentField.asFloat()
    override fun decodeDouble(): Double = currentField.asDouble()
    override fun decodeChar(): Char = currentField.asString().first()
    override fun decodeString(): String {
        if (readingMapKey) {
            readingMapKey = false
            return currentMapKey ?: error("Expected map key string")
        }
        return currentField.asString()
    }
    override fun decodeEnum(enumDescriptor: SerialDescriptor): Int {
        val tag = currentField.asInt()
        return enumTags(enumDescriptor).indexOf(tag).also { require(it >= 0) { "Unknown enum tag $tag" } }
    }
}

private fun enumTags(descriptor: SerialDescriptor): List<Int> {
    val annotations = List(descriptor.elementsCount) { index ->
        descriptor.getElementAnnotations(index).filterIsInstance<Tag>().singleOrNull()
    }
    if (annotations.all { it == null }) return List(descriptor.elementsCount) { it }
    require(annotations.all { it != null }) { "All enum entries require @Tag when any entry is tagged" }
    val tags = annotations.map { requireNotNull(it).value }
    require(tags.all { it >= 0 } && tags.toSet().size == tags.size) { "Enum tags must be unique and nonnegative" }
    return tags
}
