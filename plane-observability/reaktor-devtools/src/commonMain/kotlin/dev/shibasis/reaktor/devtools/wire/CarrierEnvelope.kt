package dev.shibasis.reaktor.devtools.wire

import dev.shibasis.reaktor.devtools.DevToolsRffi
import dev.shibasis.reaktor.devtools.DevToolsRffiFrame
import dev.shibasis.reaktor.devtools.DevToolsWireLE
import dev.shibasis.reaktor.remote.protocol.Hello
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiFrameDecoder
import dev.shibasis.reaktor.remote.protocol.RffiFrameEncoder
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol

/**
 * The DevTools carrier gives the kind, flags, and body their own meaning. An empty EVENT
 * lets the RFFI/1.1 codec read and write the shared envelope fields without interpreting the body.
 */
internal object CarrierEnvelope {
    private const val HEADER_SIZE = RffiProtocol.HEADER_BYTES
    private const val LENGTH_OFFSET = HEADER_SIZE - Int.SIZE_BYTES
    private val encoder = RffiFrameEncoder()
    private val localHello = Hello().encode().let { payload ->
        val header = RffiHeader(RffiProtocol.KIND_HANDSHAKE, 0, 0, 0, payload.size)
        encoder.encode(RffiFrame(header, payload))
    }

    fun encode(frame: DevToolsRffiFrame): ByteArray {
        val header = RffiHeader(RffiProtocol.KIND_EVENT, 0, frame.callId, frame.opIdOrStatus, 0)
        val out = encoder.encode(RffiFrame(header)).copyOf(HEADER_SIZE + frame.payload.size)
        DevToolsWireLE.putI32(out, 0, DevToolsRffi.packWord0(frame.kind, frame.flags))
        DevToolsWireLE.putI32(out, LENGTH_OFFSET, frame.payload.size)
        frame.payload.copyInto(out, HEADER_SIZE)
        return out
    }

    fun decode(bytes: ByteArray, offset: Int, length: Int): DevToolsRffiFrame? {
        if (offset < 0 || length < HEADER_SIZE || offset > bytes.size - length) return null
        val word = DevToolsWireLE.getI32(bytes, offset)
        if (!DevToolsRffi.isValidWord0(word)) return null
        val size = DevToolsWireLE.getI32(bytes, offset + LENGTH_OFFSET)
        if (size !in 0..DevToolsRffi.MAX_PAYLOAD_BYTES || size > length - HEADER_SIZE) return null
        val bodyStart = offset + HEADER_SIZE
        val header = readHeader(bytes.copyOfRange(offset, bodyStart))
        return DevToolsRffiFrame(
            DevToolsRffi.kindOf(word), DevToolsRffi.flagsOf(word), header.callId, header.opIdOrStatus,
            bytes.copyOfRange(bodyStart, bodyStart + size),
        )
    }

    private fun readHeader(bytes: ByteArray): RffiHeader {
        DevToolsWireLE.putI32(bytes, 0, DevToolsRffi.packWord0(RffiProtocol.KIND_EVENT))
        DevToolsWireLE.putI32(bytes, LENGTH_OFFSET, 0)
        val decoder = RffiFrameDecoder()
        decoder.feed(localHello)
        decoder.authenticate()
        return decoder.feed(bytes).single().header
    }
}
