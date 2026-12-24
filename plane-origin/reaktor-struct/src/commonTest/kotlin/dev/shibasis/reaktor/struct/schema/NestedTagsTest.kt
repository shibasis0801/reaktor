package dev.shibasis.reaktor.struct.schema

import dev.shibasis.reaktor.struct.Tag
import dev.shibasis.reaktor.struct.evolution.SchemaBinder
import dev.shibasis.reaktor.struct.serialization.ReaktorStructFormat
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Batch<T>(@Tag(4) val items: List<T>)

@Serializable
private data class Wrapper<T>(@Tag(8) val value: T?)

@Serializable
@SerialName("Entry")
private data class OriginalEntry(@Tag(9) val id: Int, @Tag(1) val name: String)

@Serializable
@SerialName("Entry")
private data class RevisedEntry(@Tag(1) val label: String, @Tag(9) val key: Int)

class NestedTagsTest {
    @Test
    fun secondGenericRowUsesTheRegisteredPrototypeAcrossTaggedRenamesAndEmptyBatches() {
        val old = Batch.serializer(Wrapper.serializer(OriginalEntry.serializer()))
        val new = Batch.serializer(Wrapper.serializer(RevisedEntry.serializer()))
        val before = Batch(listOf(Wrapper<OriginalEntry>(null), Wrapper(OriginalEntry(3, "three"))))
        val after = Batch(listOf(Wrapper<RevisedEntry>(null), Wrapper(RevisedEntry("three", 3))))
        val format = ReaktorStructFormat.Default
        val previous = format.encodeToByteArray(old, before)
        val current = format.encodeToByteArray(new, after)
        assertContentEquals(previous, current)
        assertEquals(after, format.decodeFromByteArray(new, previous))
        val empty = format.encodeToByteArray(new, Batch(emptyList()))
        assertEquals(
            BlockVerifier.parseShapes(current).first.map { it.fingerprint },
            BlockVerifier.parseShapes(empty).first.map { it.fingerprint },
        )
    }

    @Test
    fun reusedRecursionScratchCannotAuthorizeStaleNestedArrayTypes() {
        fun schema(kind: SlotKind): List<ShapeDef> {
            val child = taggedShape("Item", listOf(9 to FieldDef("value", kind)))
            val items = FieldDef("items", SlotKind.ARRAY, SlotKind.STRUCT, aux = 1)
            return listOf(child, taggedShape("Batch", listOf(4 to items), listOf(child)))
        }
        val scratch = mutableSetOf<Long>()
        val initial = schema(SlotKind.I32)
        val changed = schema(SlotKind.STR)
        assertNotNull(SchemaBinder.bind(initial, 2, initial, 2, scratch).first)
        repeat(2) { assertNull(SchemaBinder.bind(initial, 2, changed, 2, scratch).first) }
        assertTrue(assertNotNull(SchemaBinder.bind(changed, 2, changed, 2, scratch).first).identical)
    }
}
