package dev.shibasis.reaktor.struct.rev41

import dev.shibasis.reaktor.struct.EnumTags
import dev.shibasis.reaktor.struct.Tag
import dev.shibasis.reaktor.struct.serialization.ReaktorStructFormat
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Serializable
private enum class FirstColor {
    @Tag(17)
    RED,

    @Tag(42)
    BLUE,
}

@Serializable
private enum class SecondColor {
    @Tag(42)
    BLUE,

    @Tag(17)
    RED,
}

@Serializable
@SerialName("Palette")
private data class FirstPalette(val color: FirstColor)

@Serializable
@SerialName("Palette")
private data class SecondPalette(val color: SecondColor)

@Serializable
private enum class RepeatedTag {
    @Tag(3)
    A,

    @Tag(3)
    B,
}

@Serializable
private data class DuplicatePalette(val color: RepeatedTag)

class EnumTagTest {
    @Test
    fun reorderingEnumEntriesKeepsTheSameWireValue() {
        val format = ReaktorStructFormat()
        val first = format.encodeToByteArray(FirstPalette.serializer(), FirstPalette(FirstColor.BLUE))
        val second = format.encodeToByteArray(SecondPalette.serializer(), SecondPalette(SecondColor.BLUE))
        assertContentEquals(first, second)
        assertEquals(SecondPalette(SecondColor.BLUE), format.decodeFromByteArray(SecondPalette.serializer(), first))
    }

    @Test
    fun duplicateAndUnknownTagsAreRejected() {
        val format = ReaktorStructFormat()
        assertFailsWith<IllegalArgumentException> {
            format.encodeToByteArray(DuplicatePalette.serializer(), DuplicatePalette(RepeatedTag.A))
        }
        val tags = EnumTags(listOf(17 to FirstColor.RED, 42 to FirstColor.BLUE))
        assertEquals(42, tags.encode(FirstColor.BLUE))
        assertEquals(FirstColor.RED, tags.decode(17))
        assertFailsWith<IllegalArgumentException> { tags.decode(99) }
    }
}
