package dev.shibasis.reaktor.struct.schema

import dev.shibasis.reaktor.struct.GeneratedStructCodec
import dev.shibasis.reaktor.struct.StructCodecRuntime
import dev.shibasis.reaktor.struct.Tag
import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.evolution.ConvertOp
import dev.shibasis.reaktor.struct.evolution.SchemaBinder
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.serialization.ReaktorStructFormat
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
@SerialName("Event")
private data class Before(@Tag(17) val value: Int, @Tag(2) val id: Int)

@Serializable
@SerialName("Event")
private data class Reordered(@Tag(2) val id: Int, @Tag(17) val renamed: Int)

@Serializable
@SerialName("Event")
private data class After(@Tag(2) val id: Int, @Tag(17) val renamed: Int, @Tag(99) val added: Int = 7)

@Serializable
private data class NullableEvent(
    @Tag(3) val note: String? = "default",
    @Tag(1) val items: List<Int>?,
    @Tag(2) val event: Before?,
)

@Serializable
private data class Mixed(@Tag(2) val id: Int, val added: Int = 7)

@Serializable
private data class Duplicate(@Tag(2) val id: Int, @Tag(2) val extra: Int)

class TaggedLayoutTest {
    private val fields = listOf(17 to FieldDef("value", SlotKind.I32), 2 to FieldDef("id", SlotKind.I32))

    @Test
    fun taggedWireKeysSurviveRenameReorderAndOptionalAddition() {
        val format = ReaktorStructFormat.Default
        val previous = format.encodeToByteArray(Before.serializer(), Before(10, 1))
        val current = format.encodeToByteArray(After.serializer(), After(1, 10, 8))
        assertEquals(After(1, 10), format.decodeFromByteArray(After.serializer(), previous))
        assertEquals(Before(10, 1), format.decodeFromByteArray(Before.serializer(), current))
        val same = format.encodeToByteArray(Reordered.serializer(), Reordered(1, 10))
        assertContentEquals(previous, same)
        val oldShape = taggedShape("Event", fields)
        val recorded = BlockVerifier.parseShapes(previous).first.single()
        assertEquals(CanonicalShapes.fingerprint(listOf(oldShape), 1), recorded.fingerprint)
        assertEquals(0x260acbf1f9cdf382L, BlockVerifier.parseShapes(current).first.single().fingerprint)
        assertFailsWith<IllegalArgumentException> { format.encodeToByteArray(Mixed.serializer(), Mixed(1)) }
        assertFailsWith<IllegalArgumentException> { format.encodeToByteArray(Duplicate.serializer(), Duplicate(1, 2)) }
        assertFailsWith<IllegalArgumentException> { fieldKey(0) }
        assertFailsWith<IllegalArgumentException> { taggedShape("Event", fields + fields) }
    }

    @Test
    fun nullFieldsAndDefaultsDoNotAlterTheShape() {
        val format = ReaktorStructFormat.Default
        val serializer = NullableEvent.serializer()
        val absent = NullableEvent(null, null, null)
        val present = NullableEvent("text", listOf(5), Before(11, 12))
        val fingerprints = listOf(absent, present).map { event ->
            val bytes = format.encodeToByteArray(serializer, event)
            assertEquals(event, format.decodeFromByteArray(serializer, bytes))
            BlockVerifier.parseShapes(bytes).first.map { it.fingerprint }
        }
        assertEquals(fingerprints.first(), fingerprints.last())
    }

    @Test
    fun nativeAndPortableLayoutOracle() {
        val declarations = fields + (99 to FieldDef("extra", SlotKind.I32, presence = 3))
        val shape = taggedShape("Event", declarations)
        assertEquals(shape, taggedShape("Event", declarations.reversed()))
        assertEquals(listOf(0, 4, 8), shape.fields.map { it.offset })
        assertEquals(12, shape.presenceOffset)
        assertEquals(16, shape.rowSize)
        assertEquals(0x260acbf1f9cdf382L, CanonicalShapes.fingerprint(listOf(shape), 1))
        val builder = BlockBuilder()
        val sid = StructCodecRuntime.addTaggedShape(builder, "Event", *declarations.reversed().toTypedArray())
        assertEquals(shape, builder.shapes[sid - 1])
        val old = taggedShape("Event", fields)
        val plan = assertNotNull(SchemaBinder.bind(listOf(old), 1, listOf(shape), 1).first)
        assertEquals(ConvertOp.ABSENT, plan.slots.last().op)
        assertNotNull(SchemaBinder.bind(listOf(shape), 1, listOf(old), 1).first)
        val changed = taggedShape("Event", listOf(2 to FieldDef("key", SlotKind.STR)))
        assertNull(SchemaBinder.bind(listOf(old), 1, listOf(changed), 1).first)
        val fixed = FieldDef("data", SlotKind.FIXED_ARRAY, SlotKind.U16, aux = 2)
        fun array(field: FieldDef) = listOf(taggedShape("Array", listOf(1 to field)))
        assertNull(SchemaBinder.bind(array(fixed), 1, array(fixed.copy(aux = 3)), 1).first)
    }

    @Test
    fun requiredBitsCannotBeDowngradedAndPreviousMinorIsBoundToItsProfile() {
        val local = WireOffer()
        val legacy = WireOffer(minor = 0)
        val previous = assertNotNull(local.negotiate(legacy))
        assertEquals(StructSpec.FEAT_CANONICAL_DIGEST, previous.features)
        val image = previous.builder().finish()
        assertTrue(previous.accepts(image))
        assertFalse(assertNotNull(local.negotiate(local)).accepts(image))
        assertTrue(BlockVerifier.verifyExternal(image).ok)
        assertNull(local.negotiate(legacy.copy(required = StructSpec.FEAT_STRING_INTERN_POOL)))
        assertNull(local.negotiate(WireOffer(major = 3)))
        assertNull(local.negotiate(WireOffer(required = 1 shl 20)))
        assertFailsWith<IllegalArgumentException> { BlockBuilder(StructSpec.FEAT_TILED_64) }
    }

    @Test
    fun generatedAndTemplateReadersRejectResealedIdentityForgeries() {
        val codec = GeneratedStructCodec<Int>(
            registerShapesFn = { it.addShape(taggedShape("Event", fields)) },
            writeRowFn = { builder, offset, number -> builder.putI32(offset, number) },
            readRowFn = { bytes, offset, _ -> LittleEndianOps.getI32(bytes, offset) },
        )
        val incompatible = GeneratedStructCodec<Int>(
            registerShapesFn = { it.addShape(taggedShape("Event", listOf(2 to FieldDef("id", SlotKind.I32)))) },
            writeRowFn = { builder, offset, number -> builder.putI32(offset, number) },
            readRowFn = { bytes, offset, _ -> LittleEndianOps.getI32(bytes, offset) },
        )
        assertFailsWith<IllegalArgumentException> { codec.decode(incompatible.encode(9)) }
        assertFailsWith<IllegalArgumentException> { codec.decodeList(incompatible.encodeList(listOf(9))) }
        val builder = BlockBuilder()
        val id = codec.registerShapes(builder)
        val template = builder.snapshotTemplate()
        template.shapeFingerprints.fill(0)
        template.prefixBytes.fill(0)
        assertEquals(codec.fingerprint, template.shapeFingerprints.single())
        assertTrue(template.prefixBytes.any { it != 0.toByte() })
        assertFailsWith<IllegalStateException> { builder.addShape(taggedShape("Event", fields)) }
        val image = codec.encode(9)
        assertEquals(9, codec.decode(image))
        assertTrue(template.verifyAndRootOffset(image, id) > 0)
        for (bytes in listOf(image, codec.encodeList(listOf(9)))) {
            val shape = LittleEndianOps.getI32(bytes, StructSpec.HDR_OFF_SHAPE_TABLE_REF) * 8
            val name = LittleEndianOps.getI32(bytes, shape + StructSpec.SHAPE_OFF_NAME_REF) * 8
            bytes[name] = 'X'.code.toByte()
            Sha256.blockDigest128(bytes).copyInto(bytes, StructSpec.HDR_OFF_DIGEST)
            val parsed = BlockVerifier.parseShapes(bytes).first
            assertFalse(BlockVerifier.verify(bytes).ok)
            assertFalse(StructCodecRuntime.shapeMatchesFingerprint(parsed, id, longArrayOf(codec.fingerprint), 0))
            assertEquals(-1, template.verifyAndRootOffset(bytes, id))
            assertFailsWith<IllegalArgumentException> { codec.decode(bytes) }
            assertFailsWith<IllegalArgumentException> { codec.decodeList(bytes) }
        }
    }
}
