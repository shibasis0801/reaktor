package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.memory.BlockOwnership
import dev.shibasis.reaktor.struct.memory.MappedBlock
import dev.shibasis.reaktor.struct.spec.StructSpec
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class FfmOwnershipTest {
    @Test
    fun fromBytesAndFromNativeBytesOwnImmutableSnapshots() {
        val bytes = Struct.build("FfmRecord") {
            i64("id", 5150L)
            str("label", "immutable-ffm-snapshot")
        }.structBytes()
        val expectedDigest = Struct.open(bytes).structDigestHex()

        val heapCopy = bytes.copyOf()
        val heapOwned = MappedBlock.fromBytes(heapCopy)
        heapOwned.use { block ->
            assertEquals(BlockOwnership.OWNED, block.ownership)
            heapCopy.fill(0)
            assertEquals(expectedDigest, block.view.digest128Hex())
            assertEquals(bytes.size.toLong(), block.view.imageLength())
        }
        assertTrue(heapOwned.isClosed)
        assertFailsWith<IllegalStateException> { heapOwned.view }

        val nativeCopy = bytes.copyOf()
        val nativeOwned = MappedBlock.fromNativeBytes(nativeCopy)
        nativeOwned.use { block ->
            assertEquals(BlockOwnership.OWNED, block.ownership)
            nativeCopy.fill(0)
            assertEquals(expectedDigest, block.view.digest128Hex())
            assertContentEquals(bytes, block.view.readBytes(0L, bytes.size))
        }
        assertTrue(nativeOwned.isClosed)
        assertFailsWith<IllegalStateException> { nativeOwned.view }
    }

    @Test
    fun retainedLeaseKeepsBackingAliveAcrossCloseAndUnmapsDeterministicallyOnCancellation(): Unit = runBlocking {
        val bytes = Struct.build("RetainedRecord") {
            i64("seq", 9001L)
            str("name", "retained-backing")
        }.structBytes()
        val tempDir = Files.createTempDirectory("rstruct-ffm-ownership")
        try {
            val file = tempDir.resolve("retained.rstruct")
            Files.write(file, bytes)

            val block = MappedBlock.openReadOnly(file, verifyDigest = true)
            assertEquals(BlockOwnership.OWNED, block.ownership)

            val leaseHeld = CompletableDeferred<Unit>()
            val blockClosed = CompletableDeferred<Unit>()
            val readCompleted = CompletableDeferred<Unit>()
            var escapedLease: MappedBlock.Lease? = null
            var leaseDigestAfterClose: String? = null

            val reader = launch {
                val lease = assertNotNull(block.retain())
                escapedLease = lease
                try {
                    leaseHeld.complete(Unit)
                    blockClosed.await()
                    leaseDigestAfterClose = lease.view.digest128Hex()
                    readCompleted.complete(Unit)
                    awaitCancellation()
                } finally {
                    lease.close()
                }
            }

            leaseHeld.await()
            assertEquals(1, block.activeBorrows)

            block.close()
            assertTrue(block.isClosed)
            assertFailsWith<IllegalStateException> { block.view }
            assertNull(block.retain())
            assertEquals(1, block.activeBorrows)

            blockClosed.complete(Unit)
            readCompleted.await()
            val expectedDigest = Struct.open(bytes).structDigestHex()
            assertEquals(expectedDigest, leaseDigestAfterClose)

            reader.cancel(CancellationException("stop reader"))
            reader.join()

            assertEquals(0, block.activeBorrows)
            val closedLease = assertNotNull(escapedLease)
            assertTrue(closedLease.isClosed)
            assertFailsWith<IllegalStateException> { closedLease.view }
            Unit
        } finally {
            Files.walk(tempDir).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    @Test
    fun borrowedSegmentDetachesOnCloseWithoutClosingCallerArena() {
        val bytes = Struct.build("BorrowedSegment") { i32("n", 7) }.structBytes()
        Arena.ofConfined().use { callerArena ->
            val segment = callerArena.allocate(bytes.size.toLong(), 8L)
            MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 0L, bytes.size)

            val borrowed = MappedBlock.borrowSegment(segment, verifyDigest = true)
            assertEquals(BlockOwnership.BORROWED, borrowed.ownership)
            assertEquals(bytes.size.toLong(), borrowed.view.imageLength())

            borrowed.close()
            assertTrue(borrowed.isClosed)
            assertFailsWith<IllegalStateException> { borrowed.view }
            assertEquals(
                StructSpec.MAJOR_VERSION,
                segment.get(ValueLayout.JAVA_SHORT_UNALIGNED, StructSpec.HDR_OFF_MAJOR.toLong()).toInt() and 0xFFFF,
            )
        }
    }
}
