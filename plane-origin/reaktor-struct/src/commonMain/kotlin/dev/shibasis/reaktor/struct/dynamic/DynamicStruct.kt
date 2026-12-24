package dev.shibasis.reaktor.struct.dynamic

import dev.shibasis.reaktor.struct.Struct
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.Str16
import dev.shibasis.reaktor.struct.memory.compareUnsignedUtf8
import dev.shibasis.reaktor.struct.memory.readBytes16
import dev.shibasis.reaktor.struct.requireSliceBounds
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.mapEntryLayout
import dev.shibasis.reaktor.struct.schema.slotSizeAlign
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import dev.shibasis.reaktor.struct.wire.DigestCheck

/**
 * Zero-copy, schema-less [Struct] implementation over any verified Rev 4 `RKSTRUCT` block.
 *
 * Users interact exclusively with [Struct] (`Struct.open(bytes)`, `Struct.build(...)`,
 * `doc["field"]`, `doc.toJson()`, `Service.call<Struct, Struct>()`).
 */
internal class BlockDocument private constructor(
    val bytes: ByteArray,
    val shapes: List<ShapeDef>,
    val features: Int,
) : Struct {
    val root: StructValue = decodeAnySlot(StructSpec.HDR_OFF_ROOT_ANY)

    val digestHex: String
        get() = buildString(32) {
            for (i in 0 until 16) {
                val b = bytes[StructSpec.HDR_OFF_DIGEST + i].toInt() and 0xFF
                append(HEX[b ushr 4])
                append(HEX[b and 0xF])
            }
        }

    override fun structBytes(): ByteArray = bytes.copyOf()

    override fun structRoot(): StructValue = root

    override fun structShapes(): List<ShapeDef> = shapes

    override fun structDigestHex(): String = digestHex

    override operator fun get(fieldName: String): StructValue = root[fieldName]

    override operator fun get(index: Int): StructValue = root[index]

    override fun has(fieldName: String): Boolean = root.has(fieldName)

    override fun toJson(pretty: Boolean): String = root.toJson(pretty)

    internal fun decodeAnySlot(off: Int): StructValue {
        val kind = SlotKind.fromCode(bytes[off].toInt() and 0xFF) ?: return StructValue.Null
        if (kind.isScalar) return StructValue.Scalar(this, kind, off + 8)
        return when (kind) {
            SlotKind.STR -> {
                StructValue.InlineOrHeapStr(this, off, isAny = true, anyLen = LittleEndianOps.getI32(bytes, off + 4))
            }

            SlotKind.BYTES -> {
                StructValue.InlineOrHeapBytes(this, off, isAny = true, anyLen = LittleEndianOps.getI32(bytes, off + 4))
            }

            SlotKind.REF -> StructValue.Row(this, LittleEndianOps.getU16(bytes, off + 2), heapOffset(off + 8))

            SlotKind.UNION -> decodeUnion(LittleEndianOps.getU16(bytes, off + 2), off + 8)

            SlotKind.ARRAY, SlotKind.MAP -> {
                val elemKind = SlotKind.fromCode(bytes[off + 1].toInt() and 0xFF) ?: SlotKind.NONE
                decodeCollection(kind, elemKind, LittleEndianOps.getU16(bytes, off + 2), heapOffset(off + 8))
            }

            else -> StructValue.Null
        }
    }

    internal fun decodeSlot(kind: SlotKind, elemKind: SlotKind, aux: Int, slotOff: Int): StructValue {
        if (kind.isScalar) return StructValue.Scalar(this, kind, slotOff)
        return when (kind) {
            SlotKind.STR -> StructValue.InlineOrHeapStr(this, slotOff, isAny = false, anyLen = 0)
            SlotKind.BYTES -> StructValue.InlineOrHeapBytes(this, slotOff, isAny = false, anyLen = 0)
            SlotKind.STRUCT -> StructValue.Row(this, aux, slotOff)
            SlotKind.REF, SlotKind.ARRAY, SlotKind.MAP -> decodeReference(kind, elemKind, aux, slotOff)
            SlotKind.FIXED_ARRAY -> StructValue.Arr(this, elemKind, 0, slotOff, aux)
            SlotKind.ANY -> decodeAnySlot(slotOff)
            SlotKind.UNION -> decodeUnion(aux, slotOff)
            else -> StructValue.Null
        }
    }

    private fun decodeReference(kind: SlotKind, elemKind: SlotKind, shapeId: Int, slotOff: Int): StructValue {
        val target = heapOffset(slotOff)
        if (target == 0) return StructValue.Null
        if (kind == SlotKind.REF) return StructValue.Row(this, shapeId, target)
        return decodeCollection(kind, elemKind, shapeId, target)
    }

    private fun decodeCollection(kind: SlotKind, elemKind: SlotKind, shapeId: Int, elem0: Int): StructValue {
        val len = LittleEndianOps.getI32(bytes, elem0 - StructSpec.ARR_SIZE_BYTES)
        return if (kind == SlotKind.ARRAY) {
            StructValue.Arr(this, elemKind, shapeId, elem0, len)
        } else {
            StructValue.Dict(this, elemKind, shapeId, elem0, len)
        }
    }

    private fun decodeUnion(shapeId: Int, slotOff: Int): StructValue {
        val tag = LittleEndianOps.getI32(bytes, slotOff)
        val row = heapOffset(slotOff + 4)
        if (tag <= 0 || row == 0) return StructValue.Null
        return StructValue.Row(this, shapes[shapeId - 1].fields[tag - 1].aux, row)
    }

    private fun heapOffset(off: Int): Int = (LittleEndianOps.getU32(bytes, off) * 8L).toInt()

    companion object {
        private const val HEX = "0123456789abcdef"

        fun open(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
            verify: Boolean = true,
        ): BlockDocument {
            requireSliceBounds(bytes.size, offset, length)
            return openOwned(bytes.copyOfRange(offset, offset + length), verify = verify)
        }

        internal fun openOwned(
            ownedBytes: ByteArray,
            verify: Boolean = true,
            limits: RsLimits = RsLimits(),
            digest: DigestCheck = DigestCheck.IF_PRESENT,
            requireExactLength: Boolean = false,
            verifyFingerprints: Boolean = true,
        ): BlockDocument {
            val (shapes, err) = if (verify) {
                BlockVerifier.verifyShapes(
                    image = ownedBytes,
                    limits = limits,
                    digest = digest,
                    requireExactLength = requireExactLength,
                    verifyFingerprints = verifyFingerprints,
                )
            } else {
                BlockVerifier.parseShapes(ownedBytes)
            }
            require(err.ok) {
                "StructBlock verification failed: ${err.code} at byte ${err.byteOffset} (${err.message})"
            }
            val features = LittleEndianOps.getI32(ownedBytes, StructSpec.HDR_OFF_FEATURES)
            return BlockDocument(ownedBytes, shapes, features)
        }

        internal fun openPreverifiedOwned(
            ownedBytes: ByteArray,
            shapes: List<ShapeDef>,
            features: Int,
        ): BlockDocument = BlockDocument(ownedBytes, shapes, features)

        /**
         * Dynamically builds a self-describing, verified Rev 4 `RKSTRUCT` block without compiled classes.
         */
        fun build(
            shapeName: String = "Dynamic",
            features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
            configure: StructBuilder.() -> Unit,
        ): BlockDocument {
            val rootSpec = StructBuilder(shapeName).apply(configure)
            val b = BlockBuilder(features, 512)
            val shapeIdBySpec = HashMap<StructBuilder, Int>()
            val rootSid = registerDynamicShape(b, rootSpec, shapeIdBySpec)
            b.writeShapeTable()
            val rootShape = b.shapes[rootSid - 1]
            val rowOff = b.allocHeap(rootShape.rowSize, rootShape.alignment)
            b.setRootRef(rootSid, rowOff ushr 3)
            writeDynamicRow(b, rootShape, rowOff, rootSpec)
            return openOwned(b.finish(), verify = false)
        }

        private fun registerDynamicShape(
            b: BlockBuilder,
            spec: StructBuilder,
            ids: HashMap<StructBuilder, Int>,
        ): Int {
            ids[spec]?.let { return it }
            val fields = ArrayList<FieldDef>(spec.entries.size)
            var optIdx = 0
            for (e in spec.entries) {
                val presence = if (e.optional) ++optIdx else 0
                when (e) {
                    is DynField.Row -> {
                        val subSid = registerDynamicShape(b, e.nested, ids)
                        fields.add(FieldDef(e.name, SlotKind.STRUCT, aux = subSid, presence = presence))
                    }

                    is DynField.RowArray -> {
                        val subSid = registerDynamicShape(b, e.prototype, ids)
                        fields.add(
                            FieldDef(
                                e.name, SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = subSid, presence = presence,
                            ),
                        )
                    }

                    is DynField.ScalarArray -> {
                        fields.add(FieldDef(e.name, SlotKind.ARRAY, elemKind = e.elemKind, presence = presence))
                    }

                    is DynField.StrMap -> {
                        fields.add(FieldDef(e.name, SlotKind.MAP, elemKind = e.valKind, presence = presence))
                    }

                    is DynField.Primitive -> {
                        fields.add(FieldDef(e.name, e.kind, presence = presence))
                    }
                }
            }
            val shape = ShapeDef(name = spec.shapeName, fields = fields).also { it.finalizeLayout(b.shapes) }
            val sid = b.addShape(shape)
            ids[spec] = sid
            return sid
        }

        private fun writeDynamicRow(
            b: BlockBuilder,
            shape: ShapeDef,
            rowOff: Int,
            spec: StructBuilder,
        ) {
            for (e in spec.entries) {
                val f = shape.fields.first { it.name == e.name }
                require(e.matches(f)) { "Field '${e.name}' differs from its array prototype" }
                if ((f.presence and 0x7FFF) != 0) {
                    if (e.isAbsent) continue
                    b.setPresenceBit(rowOff, shape.presenceOffset, (f.presence and 0x7FFF) - 1)
                }
                val slot = rowOff + f.offset
                when (e) {
                    is DynField.Primitive -> writePrimitive(b, slot, e.kind, e.value)

                    is DynField.Row -> writeDynamicRow(b, b.shapes[f.aux - 1], slot, e.nested)

                    is DynField.RowArray -> writeRowArray(b, slot, e, b.shapes[f.aux - 1])

                    is DynField.ScalarArray -> {
                        val sa = slotSizeAlign(e.elemKind, SlotKind.NONE, 0, b.shapes)!!
                        val (elem0, ref) = b.allocArray(e.values.size, sa.size, sa.align, e.values.size)
                        b.putI32(slot, ref)
                        for (i in e.values.indices) {
                            writePrimitive(b, elem0 + i * sa.size, e.elemKind, e.values[i])
                        }
                    }

                    is DynField.StrMap -> writeStringMap(b, slot, e)
                }
            }
        }

        private fun DynField.matches(field: FieldDef): Boolean {
            if (optional && (field.presence and 0x7FFF) == 0) return false
            return when (this) {
                is DynField.Primitive -> kind == field.kind
                is DynField.Row -> field.kind == SlotKind.STRUCT
                is DynField.RowArray -> field.kind == SlotKind.ARRAY && field.elemKind == SlotKind.STRUCT
                is DynField.ScalarArray -> field.kind == SlotKind.ARRAY && field.elemKind == elemKind
                is DynField.StrMap -> field.kind == SlotKind.MAP && field.elemKind == valKind
            }
        }

        private fun writeRowArray(
            b: BlockBuilder,
            slot: Int,
            array: DynField.RowArray,
            shape: ShapeDef,
        ) {
            val (elem0, ref) = b.allocArray(array.rows.size, shape.rowSize, shape.alignment)
            b.putI32(slot, ref)
            for (i in array.rows.indices) {
                writeDynamicRow(b, shape, elem0 + i * shape.rowSize, array.rows[i])
            }
        }

        private fun writeStringMap(b: BlockBuilder, slot: Int, map: DynField.StrMap) {
            val layout = mapEntryLayout(map.valKind, 0, b.shapes)!!
            val (elem0, ref) = b.allocMap(map.pairs.size, layout.entrySize, layout.entryAlign)
            b.putI32(slot, ref)
            val sorted = map.pairs.sortedWith { left, right -> compareUnsignedUtf8(left.first, right.first) }
            for (i in sorted.indices) {
                val entryOff = elem0 + i * layout.entrySize
                b.writeStr16(entryOff, sorted[i].first)
                writePrimitive(b, entryOff + layout.valOff, map.valKind, sorted[i].second)
            }
        }

        private fun writePrimitive(b: BlockBuilder, slot: Int, kind: SlotKind, value: Any?) {
            when (kind) {
                SlotKind.BOOL -> b.putBool(slot, value as Boolean)
                SlotKind.I8, SlotKind.U8 -> b.putByte(slot, (value as Number).toByte())
                SlotKind.I16 -> b.putI16(slot, (value as Number).toShort())
                SlotKind.I32, SlotKind.U32 -> b.putI32(slot, (value as Number).toInt())
                SlotKind.I64, SlotKind.U64 -> b.putI64(slot, (value as Number).toLong())
                SlotKind.U16 -> b.putU16(slot, (value as Number).toInt() and 0xFFFF)
                SlotKind.F32 -> b.putF32(slot, (value as Number).toFloat())
                SlotKind.F64 -> b.putF64(slot, (value as Number).toDouble())
                SlotKind.STR -> b.writeStr16(slot, value as String)
                SlotKind.BYTES -> b.writeBytes16(slot, value as ByteArray)
                else -> error("Unsupported dynamic primitive kind: $kind")
            }
        }
    }
}

// The typed accessors are part of the public Struct API.
@Suppress("RedundantPackagePrefix", "TooManyFunctions")
sealed class StructValue {
    abstract val kind: SlotKind
    val isNull: Boolean get() = this === Null

    open val shapeName: String? get() = null
    open val shapeFingerprint: Long get() = 0L
    open val keys: List<String> get() = emptyList()
    open val size: Int get() = 0

    open operator fun get(fieldName: String): StructValue = Null
    open operator fun get(index: Int): StructValue = Null
    open fun has(fieldName: String): Boolean = false

    open fun asBooleanOrNull(): Boolean? = null
    open fun asIntOrNull(): Int? = null
    open fun asLongOrNull(): Long? = null
    open fun asFloatOrNull(): Float? = null
    open fun asDoubleOrNull(): Double? = null
    open fun asStringOrNull(): String? = null
    open fun asBytesOrNull(): ByteArray? = null

    fun asBoolean(): Boolean = asBooleanOrNull() ?: error("Expected BOOL, got $kind")
    fun asInt(): Int = asIntOrNull() ?: error("Expected INT, got $kind")
    fun asLong(): Long = asLongOrNull() ?: error("Expected LONG, got $kind")
    fun asFloat(): Float = asFloatOrNull() ?: error("Expected FLOAT, got $kind")
    fun asDouble(): Double = asDoubleOrNull() ?: error("Expected DOUBLE, got $kind")
    fun asString(): String = asStringOrNull() ?: error("Expected STR, got $kind")
    fun asBytes(): ByteArray = asBytesOrNull() ?: error("Expected BYTES, got $kind")

    fun asList(): List<StructValue> = List(size) { this[it] }

    fun toJson(pretty: Boolean = false): String = buildString {
        appendJson(this, if (pretty) 0 else -1)
    }

    internal abstract fun appendJson(sb: StringBuilder, indent: Int)

    object Null : StructValue() {
        override val kind: SlotKind get() = SlotKind.NONE
        override fun appendJson(sb: StringBuilder, indent: Int) {
            sb.append("null")
        }
        override fun toString(): String = "null"
    }

    class Scalar internal constructor(
        private val doc: BlockDocument,
        override val kind: SlotKind,
        private val off: Int,
    ) : StructValue() {
        override fun asBooleanOrNull(): Boolean? =
            if (kind == SlotKind.BOOL) doc.bytes[off].toInt() != 0 else null

        override fun asIntOrNull(): Int? = when (kind) {
            SlotKind.I8 -> doc.bytes[off].toInt()
            SlotKind.U8 -> doc.bytes[off].toInt() and 0xFF
            SlotKind.I16 -> LittleEndianOps.getU16(doc.bytes, off).toShort().toInt()
            SlotKind.U16 -> LittleEndianOps.getU16(doc.bytes, off)
            SlotKind.I32, SlotKind.U32 -> LittleEndianOps.getI32(doc.bytes, off)
            SlotKind.I64, SlotKind.U64 -> LittleEndianOps.getI64(doc.bytes, off).toInt()
            else -> null
        }

        override fun asLongOrNull(): Long? = when (kind) {
            SlotKind.I8 -> doc.bytes[off].toLong()
            SlotKind.U8 -> (doc.bytes[off].toInt() and 0xFF).toLong()
            SlotKind.I16 -> LittleEndianOps.getU16(doc.bytes, off).toShort().toLong()
            SlotKind.U16 -> LittleEndianOps.getU16(doc.bytes, off).toLong()
            SlotKind.I32 -> LittleEndianOps.getI32(doc.bytes, off).toLong()
            SlotKind.U32 -> LittleEndianOps.getU32(doc.bytes, off)
            SlotKind.I64, SlotKind.U64 -> LittleEndianOps.getI64(doc.bytes, off)
            else -> null
        }

        override fun asFloatOrNull(): Float? = when (kind) {
            SlotKind.F32 -> LittleEndianOps.getF32(doc.bytes, off)
            SlotKind.F64 -> LittleEndianOps.getF64(doc.bytes, off).toFloat()
            else -> asLongOrNull()?.toFloat()
        }

        override fun asDoubleOrNull(): Double? = when (kind) {
            SlotKind.F32 -> LittleEndianOps.getF32(doc.bytes, off).toDouble()
            SlotKind.F64 -> LittleEndianOps.getF64(doc.bytes, off)
            else -> asLongOrNull()?.toDouble()
        }

        override fun appendJson(sb: StringBuilder, indent: Int) {
            when (kind) {
                SlotKind.BOOL -> sb.append(asBoolean())
                SlotKind.F32 -> sb.append(LittleEndianOps.getF32(doc.bytes, off))
                SlotKind.F64 -> sb.append(LittleEndianOps.getF64(doc.bytes, off))
                SlotKind.U64 -> sb.append(LittleEndianOps.getI64(doc.bytes, off).toULong().toString())
                else -> sb.append(asLong())
            }
        }

        override fun toString(): String = toJson(false)
    }

    class InlineOrHeapStr internal constructor(
        private val doc: BlockDocument,
        private val slotOff: Int,
        private val isAny: Boolean,
        private val anyLen: Int,
    ) : StructValue() {
        override val kind: SlotKind get() = SlotKind.STR
        override fun asStringOrNull(): String {
            if (!isAny) return Str16.read(doc.bytes, slotOff)
            return if (anyLen <= StructSpec.ANY_STR_INLINE_MAX) {
                doc.bytes.decodeToString(slotOff + 8, slotOff + 8 + anyLen)
            } else {
                val at = (LittleEndianOps.getU32(doc.bytes, slotOff + 12) * 8L).toInt()
                doc.bytes.decodeToString(at, at + anyLen)
            }
        }

        override fun appendJson(sb: StringBuilder, indent: Int) {
            appendJsonString(sb, asString())
        }

        override fun toString(): String = asString()
    }

    class InlineOrHeapBytes internal constructor(
        private val doc: BlockDocument,
        private val slotOff: Int,
        private val isAny: Boolean,
        private val anyLen: Int,
    ) : StructValue() {
        override val kind: SlotKind get() = SlotKind.BYTES
        override fun asBytesOrNull(): ByteArray {
            if (!isAny) return readBytes16(doc.bytes, slotOff)
            return if (anyLen <= StructSpec.ANY_STR_INLINE_MAX) {
                doc.bytes.copyOfRange(slotOff + 8, slotOff + 8 + anyLen)
            } else {
                val at = (LittleEndianOps.getU32(doc.bytes, slotOff + 12) * 8L).toInt()
                doc.bytes.copyOfRange(at, at + anyLen)
            }
        }

        override fun appendJson(sb: StringBuilder, indent: Int) {
            val b = asBytes()
            sb.append('[')
            for (i in b.indices) {
                if (i > 0) sb.append(',')
                sb.append(b[i].toInt() and 0xFF)
            }
            sb.append(']')
        }
    }

    class Row internal constructor(
        private val doc: BlockDocument,
        val shapeId: Int,
        val rowOff: Int,
    ) : StructValue() {
        val shape: ShapeDef get() = doc.shapes[shapeId - 1]
        override val kind: SlotKind get() = SlotKind.STRUCT
        override val shapeName: String get() = shape.name
        override val shapeFingerprint: Long get() = shape.fingerprint
        override val keys: List<String> get() = shape.fields.map { it.name }
        override val size: Int get() = shape.fields.size

        private fun findField(fieldName: String): FieldDef? {
            val fields = shape.fields
            var lo = 0
            var hi = fields.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = compareUnsignedUtf8(fields[mid].name, fieldName)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return fields[mid]
                }
            }
            return null
        }

        private fun isFieldPresent(f: FieldDef): Boolean {
            val opt1 = f.presence and 0x7FFF
            if (opt1 == 0) return true
            val bit = opt1 - 1
            val byteVal = doc.bytes[rowOff + shape.presenceOffset + (bit ushr 3)].toInt() and 0xFF
            return ((byteVal ushr (bit and 7)) and 1) != 0
        }

        override fun has(fieldName: String): Boolean {
            val f = findField(fieldName) ?: return false
            return isFieldPresent(f)
        }

        override operator fun get(fieldName: String): StructValue {
            val f = findField(fieldName) ?: return Null
            if (!isFieldPresent(f)) return Null
            return doc.decodeSlot(f.kind, f.elemKind, f.aux, rowOff + f.offset)
        }

        fun entries(): Map<String, StructValue> {
            val out = LinkedHashMap<String, StructValue>(shape.fields.size)
            for (f in shape.fields) {
                out[f.name] =
                    if (!isFieldPresent(f)) Null else doc.decodeSlot(f.kind, f.elemKind, f.aux, rowOff + f.offset)
            }
            return out
        }

        override fun appendJson(sb: StringBuilder, indent: Int) {
            sb.append('{')
            val fields = shape.fields
            var first = true
            for (f in fields) {
                if (!first) sb.append(',')
                first = false
                if (indent >= 0) {
                    sb.append('\n')
                    repeat(indent + 2) { sb.append(' ') }
                }
                appendJsonString(sb, f.name)
                sb.append(if (indent >= 0) ": " else ":")
                val v = if (!isFieldPresent(f)) Null else doc.decodeSlot(f.kind, f.elemKind, f.aux, rowOff + f.offset)
                v.appendJson(sb, if (indent >= 0) indent + 2 else -1)
            }
            if (!first && indent >= 0) {
                sb.append('\n')
                repeat(indent) { sb.append(' ') }
            }
            sb.append('}')
        }

        override fun toString(): String = toJson(false)
    }

    class Arr internal constructor(
        private val doc: BlockDocument,
        val elemKind: SlotKind,
        val elemShapeId: Int,
        val elem0: Int,
        override val size: Int,
    ) : StructValue() {
        override val kind: SlotKind get() = SlotKind.ARRAY
        private val stride: Int = slotSizeAlign(elemKind, SlotKind.NONE, elemShapeId, doc.shapes)?.size ?: 0

        override operator fun get(index: Int): StructValue {
            if (index !in 0 until size) return Null
            return doc.decodeSlot(elemKind, SlotKind.NONE, elemShapeId, elem0 + index * stride)
        }

        override fun appendJson(sb: StringBuilder, indent: Int) {
            sb.append('[')
            for (i in 0 until size) {
                if (i > 0) sb.append(',')
                if (indent >= 0) {
                    sb.append('\n')
                    repeat(indent + 2) { sb.append(' ') }
                }
                this[i].appendJson(sb, if (indent >= 0) indent + 2 else -1)
            }
            if (size > 0 && indent >= 0) {
                sb.append('\n')
                repeat(indent) { sb.append(' ') }
            }
            sb.append(']')
        }

        override fun toString(): String = toJson(false)
    }

    class Dict internal constructor(
        private val doc: BlockDocument,
        val valKind: SlotKind,
        val valShapeId: Int,
        val elem0: Int,
        override val size: Int,
    ) : StructValue() {
        override val kind: SlotKind get() = SlotKind.MAP
        private val layout = mapEntryLayout(valKind, valShapeId, doc.shapes)!!

        override val keys: List<String>
            get() = List(size) { i -> Str16.read(doc.bytes, elem0 + i * layout.entrySize) }

        override fun has(fieldName: String): Boolean {
            for (i in 0 until size) {
                if (Str16.read(doc.bytes, elem0 + i * layout.entrySize) == fieldName) return true
            }
            return false
        }

        override operator fun get(fieldName: String): StructValue {
            for (i in 0 until size) {
                val entryOff = elem0 + i * layout.entrySize
                if (Str16.read(doc.bytes, entryOff) == fieldName) {
                    return doc.decodeSlot(valKind, SlotKind.NONE, valShapeId, entryOff + layout.valOff)
                }
            }
            return Null
        }

        fun mapEntries(): List<Pair<String, StructValue>> = List(size) { i ->
            val entryOff = elem0 + i * layout.entrySize
            Str16.read(doc.bytes, entryOff) to
                doc.decodeSlot(valKind, SlotKind.NONE, valShapeId, entryOff + layout.valOff)
        }

        override fun appendJson(sb: StringBuilder, indent: Int) {
            sb.append('{')
            for (i in 0 until size) {
                if (i > 0) sb.append(',')
                if (indent >= 0) {
                    sb.append('\n')
                    repeat(indent + 2) { sb.append(' ') }
                }
                val entryOff = elem0 + i * layout.entrySize
                appendJsonString(sb, Str16.read(doc.bytes, entryOff))
                sb.append(if (indent >= 0) ": " else ":")
                doc.decodeSlot(valKind, SlotKind.NONE, valShapeId, entryOff + layout.valOff)
                    .appendJson(sb, if (indent >= 0) indent + 2 else -1)
            }
            if (size > 0 && indent >= 0) {
                sb.append('\n')
                repeat(indent) { sb.append(' ') }
            }
            sb.append('}')
        }

        override fun toString(): String = toJson(false)
    }
}

sealed class DynField {
    abstract val name: String
    abstract val optional: Boolean
    open val isAbsent: Boolean get() = false

    data class Primitive(
        override val name: String,
        val kind: SlotKind,
        val value: Any?,
        override val optional: Boolean = false,
    ) : DynField() {
        override val isAbsent: Boolean get() = optional && value == null
    }

    data class Row(
        override val name: String,
        val nested: StructBuilder,
        override val optional: Boolean = false,
        override val isAbsent: Boolean = false,
    ) : DynField()

    data class ScalarArray(
        override val name: String,
        val elemKind: SlotKind,
        val values: List<Any>,
        override val optional: Boolean = false,
        override val isAbsent: Boolean = false,
    ) : DynField()

    data class RowArray(
        override val name: String,
        val prototype: StructBuilder,
        val rows: List<StructBuilder>,
        override val optional: Boolean = false,
        override val isAbsent: Boolean = false,
    ) : DynField()

    data class StrMap(
        override val name: String,
        val valKind: SlotKind,
        val pairs: List<Pair<String, Any>>,
        override val optional: Boolean = false,
        override val isAbsent: Boolean = false,
    ) : DynField()
}

// Existing dynamic Struct DSL entry point.
@Suppress("RedundantPackagePrefix", "TooManyFunctions")
class StructBuilder(val shapeName: String) {
    internal val entries = ArrayList<DynField>()

    fun bool(name: String, value: Boolean) {
        entries.add(DynField.Primitive(name, SlotKind.BOOL, value))
    }
    fun i8(name: String, value: Byte) {
        entries.add(DynField.Primitive(name, SlotKind.I8, value))
    }
    fun i16(name: String, value: Short) {
        entries.add(DynField.Primitive(name, SlotKind.I16, value))
    }
    fun i32(name: String, value: Int) {
        entries.add(DynField.Primitive(name, SlotKind.I32, value))
    }
    fun i64(name: String, value: Long) {
        entries.add(DynField.Primitive(name, SlotKind.I64, value))
    }
    fun f32(name: String, value: Float) {
        entries.add(DynField.Primitive(name, SlotKind.F32, value))
    }
    fun f64(name: String, value: Double) {
        entries.add(DynField.Primitive(name, SlotKind.F64, value))
    }
    fun str(name: String, value: String) {
        entries.add(DynField.Primitive(name, SlotKind.STR, value))
    }
    fun bytes(name: String, value: ByteArray) {
        entries.add(DynField.Primitive(name, SlotKind.BYTES, value))
    }

    fun optStr(name: String, value: String?) {
        entries.add(DynField.Primitive(name, SlotKind.STR, value, optional = true))
    }
    fun optI32(name: String, value: Int?) {
        entries.add(DynField.Primitive(name, SlotKind.I32, value, optional = true))
    }
    fun optI64(name: String, value: Long?) {
        entries.add(DynField.Primitive(name, SlotKind.I64, value, optional = true))
    }
    fun optF64(name: String, value: Double?) {
        entries.add(DynField.Primitive(name, SlotKind.F64, value, optional = true))
    }

    fun strList(name: String, values: List<String>) {
        entries.add(DynField.ScalarArray(name, SlotKind.STR, values))
    }
    fun i32List(name: String, values: List<Int>) {
        entries.add(DynField.ScalarArray(name, SlotKind.I32, values))
    }
    fun i64List(name: String, values: List<Long>) {
        entries.add(DynField.ScalarArray(name, SlotKind.I64, values))
    }
    fun f64List(name: String, values: List<Double>) {
        entries.add(DynField.ScalarArray(name, SlotKind.F64, values))
    }

    fun strMap(name: String, map: Map<String, String>) {
        entries.add(DynField.StrMap(name, SlotKind.STR, map.entries.map { it.key to it.value }))
    }

    fun i64Map(name: String, map: Map<String, Long>) {
        entries.add(DynField.StrMap(name, SlotKind.I64, map.entries.map { it.key to it.value }))
    }

    fun row(name: String, nestedShapeName: String, configure: StructBuilder.() -> Unit) {
        entries.add(DynField.Row(name, StructBuilder(nestedShapeName).apply(configure)))
    }

    fun optRow(name: String, nestedShapeName: String, present: Boolean, configure: StructBuilder.() -> Unit) {
        val nested = StructBuilder(nestedShapeName).apply(configure)
        entries.add(DynField.Row(name, nested, optional = true, isAbsent = !present))
    }

    fun rowList(
        name: String,
        elementShapeName: String,
        prototype: StructBuilder.() -> Unit,
        rows: List<StructBuilder.() -> Unit>,
    ) {
        entries.add(
            DynField.RowArray(
                name = name,
                prototype = StructBuilder(elementShapeName).apply(prototype),
                rows = rows.map { StructBuilder(elementShapeName).apply(it) },
            ),
        )
    }
}

private fun appendJsonString(sb: StringBuilder, s: String) {
    sb.append('"')
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")

            '\\' -> sb.append("\\\\")

            '\b' -> sb.append("\\b")

            '\u000C' -> sb.append("\\f")

            '\n' -> sb.append("\\n")

            '\r' -> sb.append("\\r")

            '\t' -> sb.append("\\t")

            else -> if (c.code < 0x20) {
                val h = c.code.toString(16).padStart(4, '0')
                sb.append("\\u").append(h)
            } else {
                sb.append(c)
            }
        }
    }
    sb.append('"')
}
