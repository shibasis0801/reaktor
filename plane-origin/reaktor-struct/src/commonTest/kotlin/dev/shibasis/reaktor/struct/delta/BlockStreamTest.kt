package dev.shibasis.reaktor.struct.delta

import dev.shibasis.reaktor.remote.protocol.Authentication
import dev.shibasis.reaktor.remote.protocol.Capability
import dev.shibasis.reaktor.remote.protocol.Hello
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiFrameEncoder
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import dev.shibasis.reaktor.remote.protocol.SessionEvent
import dev.shibasis.reaktor.remote.protocol.SessionLimits
import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.BlockTemplate
import dev.shibasis.reaktor.struct.VerifiedImage
import dev.shibasis.reaktor.struct.crypto.ChunkDigest
import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.layer.LayerRoot
import dev.shibasis.reaktor.struct.layer.LayerRow
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BlockStreamTest {
    @Test
    fun growthAndTruncationReuseInteriorLeavesAndKeepOldBorrowsValid() {
        val stream = Connection()
        val base = block(25_000)
        val next = block(25_001)
        val retained = assertNotNull(stream.deliver(stream.frame(base)))
        retained.withBorrow { borrow ->
            val patch = stream.frame(next, base)
            assertTrue(patch.header.flags and RffiProtocol.FLAG_RS_DELTA != 0)
            assertTrue(patch.payload.size < next.imageLength / 100)
            val grown = assertNotNull(stream.deliver(patch))
            assertContentEquals(next.bytes, grown.bytes)
            assertEquals(2, grown.chunks.hashedChunkCount)
            assertContentEquals(ChunkDigest.compute(next.bytes).encode(), grown.chunks.encode())
            val shrunk = assertNotNull(stream.deliver(stream.frame(base, next)))
            assertEquals(2, shrunk.chunks.hashedChunkCount)
            assertContentEquals(base.chunks.encode(), shrunk.chunks.encode())
            assertContentEquals(base.bytes, borrow.copyBytes())
        }
    }

    @Test
    fun mismatchesAndStructurallyInvalidResultsCannotReplaceTheBase() {
        val stream = Connection()
        val base = block(4096)
        val next = block(4100)
        val patch = stream.frame(next, base)
        assertNull(stream.deliver(patch))
        val retained = assertNotNull(stream.deliver(stream.frame(base)))
        val bad = patch.payload.also { it[24]++ }
        assertNull(stream.deliver(RffiFrame(patch.header, bad)))
        val broken = base.bytes.also { it[0]++ }
        Sha256.blockDigest128(broken).copyInto(broken, StructSpec.HDR_OFF_DIGEST)
        val invalid = assertNotNull(RsDelta.diffV2(base.bytes, broken))
        val payload = invalid.encode()
        assertNull(stream.deliver(RffiFrame(patch.header.copy(payloadBytes = payload.size), payload)))
        val original = base.bytes
        assertTrue(!invalid.applyInPlace(original).ok)
        assertContentEquals(base.bytes, original)
        assertSame(retained, stream.inbound.retained)
        assertContentEquals(next.bytes, assertNotNull(stream.deliver(patch)).bytes)
        assertNull(stream.deliver(patch))
        assertContentEquals(next.bytes, stream.inbound.retained?.bytes)
    }

    @Test
    fun unnegotiatedOrUneconomicalDeltaSendsFullImages() {
        val base = block(1024)
        val next = block(1025)
        val stream = Connection(Hello(capabilities = Capability.CREDIT_BYTES))
        val full = stream.frame(next, base)
        assertEquals(RffiProtocol.FLAG_STRUCT_BLOCK, full.header.flags)
        assertContentEquals(next.bytes, assertNotNull(stream.deliver(full)).bytes)
        val corrupted = full.payload.also { it[100]++ }
        assertNull(stream.deliver(RffiFrame(full.header, corrupted)))
        assertContentEquals(next.bytes, stream.inbound.retained?.bytes)
        val tiny = Connection().frame(block(2), block(1))
        assertEquals(RffiProtocol.FLAG_STRUCT_BLOCK, tiny.header.flags)
    }

    @Test
    fun frameAndCreditBoundsAreEnforcedBeforeSending() {
        val limits = SessionLimits(maxFrameBytes = 512, streamWindowItems = 1)
        val stream = Connection(Hello(limits = limits))
        assertFailsWith<IllegalArgumentException> { stream.frame(block(1000)) }
        val local = assertNotNull(BlockTemplate.admit(BlockBuilder(features = 0).finish(), 0, Admission.LOCAL_FILE))
        assertFailsWith<IllegalArgumentException> { stream.frame(local) }
        stream.frame(block(10))
        assertNull(stream.outbound.item(block(10)))
        stream.sender.end(1)
        assertFailsWith<IllegalStateException> { stream.frame(block(10)) }
    }

    @Test
    fun legacyPatchesReuseUnchangedLeavesAndCannotBeMutatedAfterConstruction() {
        val base = block(25_000)
        val changed = base.bytes
        changed[ChunkDigest.CHUNK_BYTES + 12]++
        Sha256.blockDigest128(changed).copyInto(changed, StructSpec.HDR_OFF_DIGEST)
        val delta = assertNotNull(RsDelta.diff(base.bytes, changed))
        delta.patches.single().bytes.fill(0)
        delta.newDigest.fill(0)
        val result = assertNotNull(base.patched(delta))
        assertContentEquals(changed, result.bytes)
        assertContentEquals(ChunkDigest.compute(changed).encode(), result.chunks.encode())
        assertEquals(2, result.chunks.hashedChunkCount)
        val same = assertNotNull(result.patched(assertNotNull(RsDelta.diff(changed, changed))))
        assertEquals(0, same.chunks.hashedChunkCount)
    }

    @Test
    fun layerRejectsAnInconsistentIndexBeforeRetainingThePatch() {
        val rows = List(128) { LayerRow(it.toULong(), listOf(2u), it) }
        val base = LayerRoot.build(rows)
        val next = LayerRoot.build(rows + LayerRow(129u, listOf(5u), rows.size))
        val stream = Connection(root = 1)
        val initial = stream.event(stream.frame(base.image))
        val accepted = assertNotNull(stream.inbound.accept(initial) { LayerRoot.admit(it) })
        val bytes = next.bytes
        val schema = BlockVerifier.parseShapes(bytes).first.single()
        val row = (LittleEndianOps.getU32(bytes, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8).toInt()
        val bits = (LittleEndianOps.getU32(bytes, row + schema.fieldOffset("membership")) * 8).toInt()
        bytes[bits] = (bytes[bits].toInt() xor 1).toByte()
        Sha256.blockDigest128(bytes).copyInto(bytes, StructSpec.HDR_OFF_DIGEST)
        val invalid = assertNotNull(BlockTemplate.admit(bytes, 1, Admission.REMOTE))
        val patch = stream.frame(invalid, base.image)
        assertTrue(patch.header.flags and RffiProtocol.FLAG_RS_DELTA != 0)
        assertNull(stream.inbound.accept(stream.event(patch)) { LayerRoot.admit(it) })
        assertSame(accepted.image, stream.inbound.retained)
        val valid = stream.event(stream.frame(next.image, base.image))
        val result = assertNotNull(stream.inbound.accept(valid) { LayerRoot.admit(it) })
        assertEquals(listOf(5uL), result.query(129u))
        assertNull(accepted.query(129u))
    }

    private class Connection(hello: Hello = Hello(), root: Int = 0) {
        val sender = RffiSession()
        private val receiver = RffiSession(hello)
        val outbound: BlockStream
        val inbound: BlockStream

        init {
            val start = sender.start()
            sender.receive(receiver.start())
            receiver.receive(start)
            sender.authenticate(Authentication.Accepted(0))
            receiver.authenticate(Authentication.Accepted(0))
            assertNotNull(sender.open(1))
            val open = RffiFrame(RffiHeader(RffiProtocol.KIND_OPEN, 0, 1, 0, 0))
            assertIs<SessionEvent.Frame>(receiver.receive(open))
            outbound = BlockStream(sender, 1, root)
            inbound = BlockStream(receiver, 1, root)
        }

        fun frame(image: VerifiedImage, base: VerifiedImage? = null) = assertNotNull(outbound.item(image, base))

        fun event(frame: RffiFrame) =
            assertIs<SessionEvent.Frame>(receiver.feed(RffiFrameEncoder().encode(frame)).single())

        fun deliver(frame: RffiFrame): VerifiedImage? = inbound.accept(event(frame))
    }

    private fun block(count: Int): VerifiedImage {
        val builder = BlockBuilder()
        val (offset, ref) = builder.allocArray(count, 8, 8)
        builder.setRootArray(SlotKind.I64, 0, ref)
        repeat(count) { builder.putI64(offset + it * 8, (it + 1) * -7046029254386353131L) }
        return assertNotNull(BlockTemplate.admit(builder.finish(), 0, Admission.REMOTE))
    }
}
