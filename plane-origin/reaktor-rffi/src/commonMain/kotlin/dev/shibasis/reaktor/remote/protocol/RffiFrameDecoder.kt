package dev.shibasis.reaktor.remote.protocol

import dev.shibasis.reaktor.remote.wire.Envelope

/** Retains at most one bounded frame, and validates its header before allocating its body. */
class RffiFrameDecoder {
    private val headerBytes = ByteArray(RffiProtocol.HEADER_BYTES)
    private var pending: Read = Read.Header(0)
    private var admission: FrameAdmission = FrameAdmission.Hello
    val bufferedBytes: Int get() = when (val read = pending) {
        is Read.Header -> read.used
        is Read.Body -> RffiProtocol.HEADER_BYTES + read.used
        Read.Failed -> 0
    }

    fun authenticate(maxFrameBytes: Int = RffiProtocol.MAX_FRAME_BYTES) {
        require(maxFrameBytes in RffiProtocol.HEADER_BYTES..RffiProtocol.MAX_FRAME_BYTES)
        check(admission == FrameAdmission.AwaitingAuth && pending == Read.Header(0))
        admission = FrameAdmission.Authenticated(maxFrameBytes)
    }

    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<RffiFrame> {
        val frames = mutableListOf<RffiFrame>()
        feed(chunk, offset, length) { frames.add(it) }
        return frames
    }

    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset, onFrame: (RffiFrame) -> Unit) {
        WireBytes.checkRange(chunk, offset, length)
        check(pending != Read.Failed) { "Decoder requires reset after an invalid frame" }
        var position = offset
        val end = offset + length
        try {
            while (position < end) position += readPart(chunk, position, end, onFrame)
        } catch (failure: IllegalArgumentException) {
            pending = Read.Failed
            throw failure
        }
    }

    fun reset() {
        pending = Read.Header(0)
        admission = FrameAdmission.Hello
    }

    internal fun receivedHello() {
        if (admission == FrameAdmission.Hello) {
            check(pending == Read.Header(0))
            admission = FrameAdmission.AwaitingAuth
        }
    }

    private fun readPart(chunk: ByteArray, position: Int, end: Int, onFrame: (RffiFrame) -> Unit): Int =
        when (val read = pending) {
            is Read.Header -> readHeader(chunk, position, end, read.used, onFrame)
            is Read.Body -> readBody(chunk, position, end, read, onFrame)
            Read.Failed -> error("Invalid decoder state")
        }

    private fun readHeader(
        chunk: ByteArray,
        position: Int,
        end: Int,
        used: Int,
        onFrame: (RffiFrame) -> Unit,
    ): Int {
        val count = minOf(end - position, headerBytes.size - used)
        chunk.copyInto(headerBytes, used, position, position + count)
        if (used + count != headerBytes.size) {
            pending = Read.Header(used + count)
            return count
        }
        val header = decodeHeader()
        if (header.payloadBytes == 0) {
            pending = Read.Header(0)
            onFrame(RffiFrame(header))
        } else {
            pending = Read.Body(header, ByteArray(header.payloadBytes), 0)
        }
        return count
    }

    private fun decodeHeader(): RffiHeader {
        val header = Envelope.read(headerBytes)
        validateAdmission(header)
        return header
    }

    private fun validateAdmission(header: RffiHeader) {
        when (val current = admission) {
            FrameAdmission.Hello -> {
                require(header.kind == RffiProtocol.KIND_HANDSHAKE) { "HELLO is mandatory before authentication" }
                validateHeader(header, RffiProtocol.PREAUTH_FRAME_BYTES)
            }

            FrameAdmission.AwaitingAuth -> throw IllegalArgumentException("Peer authentication is pending")

            is FrameAdmission.Authenticated -> {
                require(header.kind != RffiProtocol.KIND_HANDSHAKE) { "Unexpected second HELLO" }
                validateHeader(header, current.maxFrameBytes)
            }
        }
    }

    private fun readBody(
        chunk: ByteArray,
        position: Int,
        end: Int,
        read: Read.Body,
        onFrame: (RffiFrame) -> Unit,
    ): Int {
        val count = minOf(end - position, read.bytes.size - read.used)
        chunk.copyInto(read.bytes, read.used, position, position + count)
        val used = read.used + count
        pending = if (used == read.bytes.size) Read.Header(0) else read.copy(used = used)
        if (used == read.bytes.size) {
            if (read.header.kind == RffiProtocol.KIND_HANDSHAKE) {
                Hello.decode(read.bytes)
                receivedHello()
            }
            onFrame(RffiFrame.fromDecoder(read.header, read.bytes))
        }
        return count
    }

    private sealed interface Read {
        data class Header(val used: Int) : Read
        data class Body(val header: RffiHeader, val bytes: ByteArray, val used: Int) : Read
        data object Failed : Read
    }

    private sealed interface FrameAdmission {
        data object Hello : FrameAdmission
        data object AwaitingAuth : FrameAdmission
        data class Authenticated(val maxFrameBytes: Int) : FrameAdmission
    }
}
