package dev.shibasis.reaktor.devtools.wire

import dev.shibasis.reaktor.devtools.DevToolsRffi
import dev.shibasis.reaktor.devtools.DevToolsRffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiFrameDecoder
import dev.shibasis.reaktor.remote.protocol.RffiFrameEncoder
import dev.shibasis.reaktor.remote.protocol.RffiSession
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CarrierEnvelopeTest {
    @Test
    fun rffi11ReadsAndWritesTheSameFrameBytes() {
        val encoder = RffiFrameEncoder()
        val hello = encoder.encode(RffiSession().start())
        val envelope = DevToolsRffiFrame(DevToolsRffi.KIND_ASK, 0, 0x01020304, 0x05060708, byteArrayOf(42))
        val bytes = envelope.encode()
        assertContentEquals(
            byteArrayOf(0x52, 0x46, 0x11, 0, 4, 3, 2, 1, 8, 7, 6, 5, 1, 0, 0, 0, 42),
            bytes,
        )

        val decoder = RffiFrameDecoder()
        assertEquals(DevToolsRffi.KIND_HANDSHAKE, decoder.feed(hello).single().header.kind)
        decoder.authenticate()
        assertEquals(emptyList(), decoder.feed(bytes, length = 7))
        val frame = decoder.feed(bytes, offset = 7).single()
        assertEquals(envelope, DevToolsRffiFrame.decode(encoder.encode(frame)))
    }

    @Test
    fun legacyCarrierKeepsOpaqueKindsFlagsAndPayloads() {
        val legacy = DevToolsRffiFrame(DevToolsRffi.KIND_HANDSHAKE, 0xff, 0, -1, byteArrayOf(1, 2, 3))
        val framed = byteArrayOf(99) + legacy.encode() + byteArrayOf(98)
        assertEquals(legacy, DevToolsRffiFrame.decode(framed, offset = 1))
        assertEquals(legacy.copy(kind = 15), DevToolsRffiFrame.decode(legacy.copy(kind = 31).encode()))
        assertNull(DevToolsRffiFrame.decode(framed, offset = 1, length = DevToolsRffi.HEADER_BYTES + 2))
        assertNull(DevToolsRffiFrame.decode(framed, offset = -1))
        assertNull(DevToolsRffiFrame.decode(framed, length = framed.size + 1))
    }

    @Test
    fun legacySizeLimitCountsThePayloadOnly() {
        val envelope = DevToolsRffiFrame(DevToolsRffi.KIND_EVENT, payload = ByteArray(DevToolsRffi.MAX_PAYLOAD_BYTES))
        val bytes = envelope.encode()
        assertEquals(envelope.payload.size, DevToolsRffiFrame.decode(bytes)?.payload?.size)
        assertNull(DevToolsRffiFrame.decode(bytes.copyOf(bytes.size - 1)))
    }
}
