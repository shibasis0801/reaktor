package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.Str16
import dev.shibasis.reaktor.struct.memory.readBytes16
import dev.shibasis.reaktor.struct.schema.CanonicalShapes
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.taggedShape
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Runtime holder used by `reaktor-compiler-plugin` (K2 IR) to materialize zero-reflection
 * [StructCodec] instances for every `: Struct` type (and its transitive closure) across
 * JVM, Android, iOS Native, and JS without synthetic IR fake-override fragility.
 */
class GeneratedStructCodec<T>(
    override val features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
    private val registerShapesFn: (BlockBuilder) -> Int,
    private val writeRowFn: (BlockBuilder, Int, T) -> Unit,
    private val readRowFn: (ByteArray, Int, List<ShapeDef>) -> T,
) : StructCodec<T> {
    override val schema: ShapeDef
    override val fingerprint: Long

    init {
        val probe = BlockBuilder(features = 0, initialCap = 256)
        val sid = registerShapesFn(probe)
        schema = probe.shapes[sid - 1]
        fingerprint = CanonicalShapes.fingerprint(probe.shapes, sid)
        schema.fingerprint = fingerprint
    }

    override fun registerShapes(builder: BlockBuilder): Int = registerShapesFn(builder)
    override fun writeRow(builder: BlockBuilder, rowOff: Int, value: T) = writeRowFn(builder, rowOff, value)
    override fun readRow(image: ByteArray, rowOff: Int, shapes: List<ShapeDef>): T = readRowFn(image, rowOff, shapes)
}

/**
 * Zero-reflection KMP runtime helpers invoked by K2 IR-synthesized [StructCodec] code.
 */
@Suppress("TooManyFunctions")
object StructCodecRuntime {
    fun makeField(
        name: String,
        kindCode: Int,
        elemKindCode: Int,
        aux: Int,
        presence: Int,
    ): FieldDef = FieldDef(
        name = name,
        kind = SlotKind.fromCode(kindCode) ?: error("Invalid SlotKind code: $kindCode"),
        elemKind = SlotKind.fromCode(elemKindCode) ?: error("Invalid element kind: $elemKindCode"),
        aux = aux,
        presence = presence,
    )

    /** Entry point for emitters that carry field tags separately from source names. */
    fun addTaggedShape(builder: BlockBuilder, name: String, vararg fields: Pair<Int, FieldDef>): Int =
        builder.addShape(taggedShape(name, fields.toList(), builder.shapes))

    fun addFinalizedShape(builder: BlockBuilder, name: String, vararg fields: FieldDef): Int {
        val list = ArrayList<FieldDef>(fields.size)
        for (f in fields) list.add(f)
        val shape = ShapeDef(name = name, fields = list).also { it.finalizeLayout(builder.shapes) }
        return builder.addShape(shape)
    }

    fun reserveShape(builder: BlockBuilder, name: String, flags: Int = 0): Int =
        builder.reserveShape(name, flags)

    fun finalizeReservedShape(builder: BlockBuilder, shapeId: Int, vararg fields: FieldDef) {
        val list = ArrayList<FieldDef>(fields.size)
        for (f in fields) list.add(f)
        builder.finalizeReservedShape(shapeId, list)
    }

    fun addUnionShape(builder: BlockBuilder, name: String, vararg variants: FieldDef): Int {
        val sid = builder.reserveShape(name, StructSpec.SFLAG_UNION)
        val list = ArrayList<FieldDef>(variants.size)
        for (v in variants) list.add(v)
        builder.finalizeReservedShape(sid, list)
        return sid
    }

    fun allocRowRef(builder: BlockBuilder, rowSize: Int, alignment: Int): Int =
        builder.allocHeap(rowSize, alignment)

    fun writeRefSlot(builder: BlockBuilder, slotOff: Int, rowOff: Int) {
        builder.putI32(slotOff, rowOff ushr 3)
    }

    fun readRefRowOff(image: ByteArray, slotOff: Int): Int =
        (LittleEndianOps.getU32(image, slotOff) * 8L).toInt()

    fun writeUnionSlot(builder: BlockBuilder, slotOff: Int, tag: Int, rowOff: Int) {
        builder.writeUnionSlot(slotOff, tag, rowOff ushr 3)
    }

    fun readUnionTag(image: ByteArray, slotOff: Int): Int =
        LittleEndianOps.getU32(image, slotOff).toInt()

    fun readUnionRowOff(image: ByteArray, slotOff: Int): Int =
        (LittleEndianOps.getU32(image, slotOff + 4) * 8L).toInt()

    fun writeEmbeddedStruct(builder: BlockBuilder, slotOff: Int, value: Struct) {
        val childBytes = value.structBytes()
        val (childShapes, perr) = BlockVerifier.parseShapes(childBytes)
        require(perr.ok) { "Invalid embedded Struct block: ${perr.code}" }
        builder.copyAnyFrom(childBytes, StructSpec.HDR_OFF_ROOT_ANY, childShapes, slotOff)
    }

    fun readEmbeddedStruct(image: ByteArray, slotOff: Int, shapes: List<ShapeDef>): Struct {
        val b = BlockBuilder(StructSpec.FEAT_CANONICAL_DIGEST, 256)
        b.copyAnyFrom(image, slotOff, shapes, StructSpec.HDR_OFF_ROOT_ANY)
        return Struct.open(b.finish(), verify = false)
    }

    fun findField(shape: ShapeDef, name: String): FieldDef? {
        val fields = shape.fields
        var lo = 0
        var hi = fields.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = dev.shibasis.reaktor.struct.memory.compareUnsignedUtf8(fields[mid].name, name)
            if (cmp < 0) {
                lo = mid + 1
            } else if (cmp > 0) {
                hi = mid - 1
            } else {
                return fields[mid]
            }
        }
        return null
    }

    fun isFieldPresentInShape(image: ByteArray, rowOff: Int, shape: ShapeDef, field: FieldDef?): Boolean {
        if (field == null) return false
        val opt1 = field.presence and 0x7FFF
        if (opt1 == 0) return true
        return isPresent(image, rowOff, shape.presenceOffset, opt1 - 1)
    }

    fun readWidenedI16(image: ByteArray, rowOff: Int, f: FieldDef): Short = when (f.kind) {
        SlotKind.I8 -> image[rowOff + f.offset].toShort()
        SlotKind.I16 -> getI16(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to I16 for '${f.name}'")
    }

    fun readWidenedI32(image: ByteArray, rowOff: Int, f: FieldDef): Int = when (f.kind) {
        SlotKind.I8 -> image[rowOff + f.offset].toInt()
        SlotKind.I16 -> getI16(image, rowOff + f.offset).toInt()
        SlotKind.I32 -> getI32(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to I32 for '${f.name}'")
    }

    fun readWidenedI64(image: ByteArray, rowOff: Int, f: FieldDef): Long = when (f.kind) {
        SlotKind.I8 -> image[rowOff + f.offset].toLong()
        SlotKind.I16 -> getI16(image, rowOff + f.offset).toLong()
        SlotKind.I32 -> getI32(image, rowOff + f.offset).toLong()
        SlotKind.I64 -> getI64(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to I64 for '${f.name}'")
    }

    fun readWidenedU16(image: ByteArray, rowOff: Int, f: FieldDef): UShort = when (f.kind) {
        SlotKind.U8 -> getU8(image, rowOff + f.offset).toUShort()
        SlotKind.U16 -> getU16(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to U16 for '${f.name}'")
    }

    fun readWidenedU32(image: ByteArray, rowOff: Int, f: FieldDef): UInt = when (f.kind) {
        SlotKind.U8 -> getU8(image, rowOff + f.offset).toUInt()
        SlotKind.U16 -> getU16(image, rowOff + f.offset).toUInt()
        SlotKind.U32 -> getU32(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to U32 for '${f.name}'")
    }

    fun readWidenedU64(image: ByteArray, rowOff: Int, f: FieldDef): ULong = when (f.kind) {
        SlotKind.U8 -> getU8(image, rowOff + f.offset).toULong()
        SlotKind.U16 -> getU16(image, rowOff + f.offset).toULong()
        SlotKind.U32 -> getU32(image, rowOff + f.offset).toULong()
        SlotKind.U64 -> getU64(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to U64 for '${f.name}'")
    }

    fun readWidenedF64(image: ByteArray, rowOff: Int, f: FieldDef): Double = when (f.kind) {
        SlotKind.F32 -> getF32(image, rowOff + f.offset).toDouble()
        SlotKind.F64 -> getF64(image, rowOff + f.offset)
        else -> error("Cannot widen ${f.kind} to F64 for '${f.name}'")
    }

    fun findShapeByName(shapes: List<ShapeDef>, name: String): ShapeDef? =
        shapes.firstOrNull { it.name == name }

    fun rootShapeId(image: ByteArray): Int =
        LittleEndianOps.getU16(image, StructSpec.HDR_OFF_ROOT_ANY + 2)

    fun shapeAt(shapes: List<ShapeDef>, shapeId: Int): ShapeDef =
        shapes[shapeId - 1]

    fun shapeMatchesFingerprint(
        shapes: List<ShapeDef>,
        shapeId: Int,
        expectedFps: LongArray,
        compileIdx: Int,
    ): Boolean = shapeId in 1..shapes.size && compileIdx in expectedFps.indices &&
        shapes[shapeId - 1].fingerprint == expectedFps[compileIdx] &&
        CanonicalShapes.fingerprint(shapes, shapeId) == expectedFps[compileIdx]

    fun fieldOffset(field: FieldDef): Int = field.offset
    fun fieldAux(field: FieldDef): Int = field.aux
    fun fieldKindCode(field: FieldDef): Int = field.kind.code
    fun fieldElemKindCode(field: FieldDef): Int = field.elemKind.code

    fun throwMissingField(shapeName: String, fieldName: String): Nothing =
        throw IllegalStateException("Missing required field '$fieldName' while decoding evolved '$shapeName'")

    fun throwUnknownUnionTag(unionName: String, tag: Int): Nothing =
        throw IllegalStateException("Unknown union tag $tag while decoding '$unionName'")

    fun throwUnknownUnionVariant(unionName: String, variantName: String): Nothing =
        throw IllegalStateException("Unknown union variant '$variantName' while decoding '$unionName'")

    fun durationToNanos(d: Duration): Long = d.inWholeNanoseconds
    fun nanosToDuration(ns: Long): Duration = ns.nanoseconds

    fun unionVariantNameById(shapes: List<ShapeDef>, unionShapeId: Int, tag: Int): String {
        val u = shapes[unionShapeId - 1]
        require(tag in 1..u.fields.size) { "Union tag $tag out of bounds for '${u.name}'" }
        return u.fields[tag - 1].name
    }

    fun unionVariantAuxById(shapes: List<ShapeDef>, unionShapeId: Int, tag: Int): Int {
        val u = shapes[unionShapeId - 1]
        require(tag in 1..u.fields.size) { "Union tag $tag out of bounds for '${u.name}'" }
        return u.fields[tag - 1].aux
    }

    fun arrayElemStride(shapes: List<ShapeDef>, elemKindCode: Int, aux: Int): Int {
        val ek = SlotKind.fromCode(elemKindCode) ?: error("Invalid elemKind $elemKindCode")
        val (sz, _) = dev.shibasis.reaktor.struct.schema.slotSizeAlign(ek, SlotKind.NONE, aux, shapes)
            ?: error("Cannot size array element kind=$ek aux=$aux")
        return sz
    }

    fun mapValOffset(shapes: List<ShapeDef>, valKindCode: Int, aux: Int): Int {
        val vk = SlotKind.fromCode(valKindCode) ?: error("Invalid valKind $valKindCode")
        val (vo, _, _) = dev.shibasis.reaktor.struct.schema.mapEntryLayout(vk, aux, shapes)
            ?: error("Cannot lay out map value kind=$vk aux=$aux")
        return vo
    }

    fun mapEntryStride(shapes: List<ShapeDef>, valKindCode: Int, aux: Int): Int {
        val vk = SlotKind.fromCode(valKindCode) ?: error("Invalid valKind $valKindCode")
        val (_, es, _) = dev.shibasis.reaktor.struct.schema.mapEntryLayout(vk, aux, shapes)
            ?: error("Cannot lay out map value kind=$vk aux=$aux")
        return es
    }

    fun unionVariantName(shapes: List<ShapeDef>, unionShapeName: String, tag: Int): String {
        val u = shapes.firstOrNull { it.name == unionShapeName && (it.flags and StructSpec.SFLAG_UNION) != 0 }
            ?: error("Union shape '$unionShapeName' not found in block")
        require(tag in 1..u.fields.size) { "Union tag $tag out of bounds for '$unionShapeName'" }
        return u.fields[tag - 1].name
    }

    fun isPresent(image: ByteArray, rowOff: Int, presenceOffset: Int, bitIndex: Int): Boolean {
        val b = image[rowOff + presenceOffset + (bitIndex ushr 3)].toInt() and 0xFF
        return ((b ushr (bitIndex and 7)) and 1) != 0
    }

    fun getBool(image: ByteArray, off: Int): Boolean = image[off].toInt() != 0
    fun getI8(image: ByteArray, off: Int): Byte = image[off]
    fun getI16(image: ByteArray, off: Int): Short = LittleEndianOps.getU16(image, off).toShort()
    fun getI32(image: ByteArray, off: Int): Int = LittleEndianOps.getI32(image, off)
    fun getI64(image: ByteArray, off: Int): Long = LittleEndianOps.getI64(image, off)
    fun getU8(image: ByteArray, off: Int): UByte = image[off].toUByte()
    fun getU16(image: ByteArray, off: Int): UShort = LittleEndianOps.getU16(image, off).toUShort()
    fun getU32(image: ByteArray, off: Int): UInt = LittleEndianOps.getI32(image, off).toUInt()
    fun getU64(image: ByteArray, off: Int): ULong = LittleEndianOps.getI64(image, off).toULong()
    fun getF32(image: ByteArray, off: Int): Float = LittleEndianOps.getF32(image, off)
    fun getF64(image: ByteArray, off: Int): Double = LittleEndianOps.getF64(image, off)
    fun getStr(image: ByteArray, off: Int): String = Str16.read(image, off)
    fun getBytes(image: ByteArray, off: Int): ByteArray = readBytes16(image, off)

    fun putU8(b: BlockBuilder, off: Int, v: UByte) {
        b.putByte(off, v.toByte())
    }
    fun putU16Val(b: BlockBuilder, off: Int, v: UShort) {
        b.putU16(off, v.toInt())
    }
    fun putU32Val(b: BlockBuilder, off: Int, v: UInt) {
        b.putI32(off, v.toInt())
    }
    fun putU64Val(b: BlockBuilder, off: Int, v: ULong) {
        b.putI64(off, v.toLong())
    }

    fun <E> writeArray(
        b: BlockBuilder,
        slotOff: Int,
        items: Collection<E>,
        elemSize: Int,
        elemAlign: Int,
        writeElem: (BlockBuilder, Int, E) -> Unit,
    ) {
        val count = items.size
        val (elem0, ref) = b.allocArray(count, elemSize, elemAlign, count)
        b.putI32(slotOff, ref)
        var off = elem0
        for (item in items) {
            writeElem(b, off, item)
            off += elemSize
        }
    }

    fun <E> readList(
        image: ByteArray,
        slotOff: Int,
        elemSize: Int,
        readElem: (ByteArray, Int) -> E,
    ): List<E> {
        val (elem0, count) = arrayBounds(image, LittleEndianOps.getU32(image, slotOff), elemSize)
        val out = ArrayList<E>(count)
        var off = elem0
        for (i in 0 until count) {
            out.add(readElem(image, off))
            off += elemSize
        }
        return out
    }

    fun <E> readSet(
        image: ByteArray,
        slotOff: Int,
        elemSize: Int,
        readElem: (ByteArray, Int) -> E,
    ): Set<E> {
        val (elem0, count) = arrayBounds(image, LittleEndianOps.getU32(image, slotOff), elemSize)
        val out = LinkedHashSet<E>(count)
        var off = elem0
        for (i in 0 until count) {
            out.add(readElem(image, off))
            off += elemSize
        }
        return out
    }

    fun <V> writeStringMap(
        b: BlockBuilder,
        slotOff: Int,
        map: Map<String, V>,
        valOff: Int,
        entrySize: Int,
        entryAlign: Int,
        writeVal: (BlockBuilder, Int, V) -> Unit,
    ) {
        val count = map.size
        val (elem0, ref) = b.allocMap(count, entrySize, entryAlign, count)
        b.putI32(slotOff, ref)
        var off = elem0
        val sorted = map.entries.sortedWith { left, right ->
            dev.shibasis.reaktor.struct.memory.compareUnsignedUtf8(left.key, right.key)
        }
        for ((k, v) in sorted) {
            b.writeStr16(off, k)
            writeVal(b, off + valOff, v)
            off += entrySize
        }
    }

    fun <V> readStringMap(
        image: ByteArray,
        slotOff: Int,
        valOff: Int,
        entrySize: Int,
        readVal: (ByteArray, Int) -> V,
    ): Map<String, V> {
        val (elem0, count) = arrayBounds(image, LittleEndianOps.getU32(image, slotOff), entrySize)
        val out = LinkedHashMap<String, V>(count)
        var off = elem0
        for (i in 0 until count) {
            val k = Str16.read(image, off)
            out[k] = readVal(image, off + valOff)
            off += entrySize
        }
        return out
    }

    fun <K, V> writeGenericMap(
        b: BlockBuilder,
        slotOff: Int,
        map: Map<K, V>,
        entrySize: Int,
        entryAlign: Int,
        keyOff: Int,
        valOff: Int,
        writeKey: (BlockBuilder, Int, K) -> Unit,
        writeVal: (BlockBuilder, Int, V) -> Unit,
    ) {
        val count = map.size
        val (elem0, ref) = b.allocArray(count, entrySize, entryAlign, count)
        b.putI32(slotOff, ref)
        var off = elem0
        for ((k, v) in map) {
            writeKey(b, off + keyOff, k)
            writeVal(b, off + valOff, v)
            off += entrySize
        }
    }

    fun <K, V> readGenericMap(
        image: ByteArray,
        slotOff: Int,
        entrySize: Int,
        keyOff: Int,
        valOff: Int,
        readKey: (ByteArray, Int) -> K,
        readVal: (ByteArray, Int) -> V,
    ): Map<K, V> {
        val (elem0, count) = arrayBounds(image, LittleEndianOps.getU32(image, slotOff), entrySize)
        val out = LinkedHashMap<K, V>(count)
        var off = elem0
        for (i in 0 until count) {
            val k = readKey(image, off + keyOff)
            out[k] = readVal(image, off + valOff)
            off += entrySize
        }
        return out
    }

    fun shapeRowSize(shapes: List<ShapeDef>, shapeId: Int): Int =
        shapes[shapeId - 1].rowSize

    fun shapeField(shapes: List<ShapeDef>, shapeId: Int, name: String): FieldDef =
        shapes[shapeId - 1].fields.first { it.name == name }

    fun <E> enumByOrdinalList(entries: List<E>, ordinal: Int, typeName: String): E {
        require(ordinal in entries.indices) {
            "Invalid wire ordinal $ordinal for enum '$typeName' (valid 0..${entries.lastIndex})"
        }
        return entries[ordinal]
    }

    fun <E> enumByOrdinalArray(values: Array<E>, ordinal: Int, typeName: String): E {
        require(ordinal in values.indices) {
            "Invalid wire ordinal $ordinal for enum '$typeName' (valid 0..${values.lastIndex})"
        }
        return values[ordinal]
    }

    fun <T> createCodec(
        features: Int,
        registerShapesFn: (BlockBuilder) -> Int,
        writeRowFn: (BlockBuilder, Int, T) -> Unit,
        readRowFn: (ByteArray, Int, List<ShapeDef>) -> T,
    ): StructCodec<T> = GeneratedStructCodec(features, registerShapesFn, writeRowFn, readRowFn)

    fun <T> createCodecWithFps(
        features: Int,
        registerShapesFn: (BlockBuilder) -> Int,
        writeRowFn: (BlockBuilder, Int, T) -> Unit,
        readRowFn: (ByteArray, Int, List<ShapeDef>, LongArray) -> T,
    ): StructCodec<T> = GeneratedStructCodecWithFps(features, registerShapesFn, writeRowFn, readRowFn)
}

class GeneratedStructCodecWithFps<T>(
    override val features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
    private val registerShapesFn: (BlockBuilder) -> Int,
    private val writeRowFn: (BlockBuilder, Int, T) -> Unit,
    private val readRowFn: (ByteArray, Int, List<ShapeDef>, LongArray) -> T,
) : StructCodec<T> {
    override val schema: ShapeDef
    override val fingerprint: Long
    private val expectedFps: LongArray

    init {
        val probe = BlockBuilder(features = 0, initialCap = 256)
        val sid = registerShapesFn(probe)
        expectedFps = LongArray(probe.shapes.size) { i ->
            CanonicalShapes.fingerprint(probe.shapes, i + 1)
        }
        schema = probe.shapes[sid - 1]
        fingerprint = expectedFps[sid - 1]
        schema.fingerprint = fingerprint
    }

    override fun registerShapes(builder: BlockBuilder): Int = registerShapesFn(builder)
    override fun writeRow(builder: BlockBuilder, rowOff: Int, value: T) = writeRowFn(builder, rowOff, value)
    override fun readRow(image: ByteArray, rowOff: Int, shapes: List<ShapeDef>): T =
        readRowFn(image, rowOff, shapes, expectedFps)
}
