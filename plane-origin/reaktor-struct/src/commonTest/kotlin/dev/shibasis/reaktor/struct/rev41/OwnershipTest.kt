package dev.shibasis.reaktor.struct.rev41

import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.BlockTemplate
import dev.shibasis.reaktor.struct.BorrowedImage
import dev.shibasis.reaktor.struct.BufferOwnership
import dev.shibasis.reaktor.struct.Struct
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnershipTest {
    @Test
    fun structOpenOwnsImmutableSnapshotAndDefensivelyCopiesExports() {
        val original = Struct.build("Account") {
            i64("id", 42L)
            str("name", "alpha-owner")
        }.structBytes()
        val expectedDigest = Struct.open(original).structDigestHex()

        val opened = Struct.open(original)
        original.fill(0)
        assertEquals(42L, opened["id"].asLong())
        assertEquals("alpha-owner", opened["name"].asString())
        assertEquals(expectedDigest, opened.structDigestHex())

        val exported = opened.structBytes()
        exported.fill(0x55)
        assertEquals(42L, opened["id"].asLong())
        assertEquals("alpha-owner", opened["name"].asString())
        assertEquals(expectedDigest, opened.structDigestHex())
    }

    @Test
    fun structOpenSliceValidatesBoundsAndIsolatesBacking() {
        val raw = Struct.build("SliceRecord") { i32("count", 99) }.structBytes()
        val padded = ByteArray(raw.size + 16) { 0x7F }
        raw.copyInto(padded, destinationOffset = 8)

        val opened = Struct.open(padded, offset = 8, length = raw.size)
        padded.fill(0)
        assertEquals(99, opened["count"].asInt())

        assertFailsWith<IllegalArgumentException> { Struct.open(padded, offset = -1, length = 8) }
        assertFailsWith<IllegalArgumentException> { Struct.open(padded, offset = 0, length = -1) }
        assertFailsWith<IllegalArgumentException> { Struct.open(padded, offset = padded.size, length = 1) }
    }

    @Test
    fun verifiedImageSeparatesOwnedAndBorrowedLifetimesDeterministically() {
        val raw = Struct.build("Record") {
            i64("key", 77L)
            str("tag", "owned-snapshot")
        }.structBytes()
        val padded = ByteArray(raw.size + 12) { 0x2A }
        raw.copyInto(padded, destinationOffset = 4)

        val verified = assertNotNull(BlockTemplate.admit(padded, 4, raw.size, 1, Admission.REMOTE))
        assertEquals(BufferOwnership.OWNED, verified.ownership)
        padded.fill(0)
        assertContentEquals(raw, verified.bytes)
        assertContentEquals(raw.copyOfRange(0, 8), verified.copySlice(0, 8))

        val struct = verified.toStruct()
        assertEquals(77L, struct["key"].asLong())
        assertEquals("owned-snapshot", struct["tag"].asString())

        var escaped: BorrowedImage? = null
        val failure = assertFailsWith<IllegalStateException> {
            verified.withBorrow { borrowed ->
                escaped = borrowed
                assertEquals(BufferOwnership.BORROWED, borrowed.ownership)
                assertFalse(borrowed.isClosed)
                assertEquals(raw.size, borrowed.imageLength)
                assertContentEquals(raw, borrowed.copyBytes())
                throw IllegalStateException("simulated abort")
            }
        }
        assertEquals("simulated abort", failure.message)

        val closedBorrow = assertNotNull(escaped)
        assertTrue(closedBorrow.isClosed)
        assertFailsWith<IllegalStateException> { closedBorrow.imageLength }
        assertFailsWith<IllegalStateException> { closedBorrow.copyBytes() }
        assertFailsWith<IllegalStateException> { closedBorrow.copySlice(0, 8) }

        assertNull(BlockTemplate.admit(raw, -1, raw.size, 1, Admission.REMOTE))
        assertNull(BlockTemplate.admit(raw, 0, raw.size + 1, 1, Admission.REMOTE))
    }
}
