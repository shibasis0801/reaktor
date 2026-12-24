package dev.shibasis.reaktor.remote.protocol

import dev.shibasis.reaktor.remote.wire.Envelope

data class RffiHeader(
    val kind: Int,
    val flags: Int,
    val callId: Int,
    val opIdOrStatus: Int,
    val payloadBytes: Int,
)

class RffiFrame private constructor(private val body: ByteArray, val header: RffiHeader) {
    constructor(header: RffiHeader, payload: ByteArray = byteArrayOf()) : this(payload.copyOf(), header)

    val payload: ByteArray get() = body.copyOf()

    init {
        require(header.payloadBytes == body.size) { "Frame length disagrees with payload" }
        require(header.flags and RffiProtocol.FLAG_HAS_DEADLINE == 0 || body.size >= 8) {
            "Frame deadline must have eight payload bytes"
        }
    }

    /** The first eight payload bytes carry the deadline when the flag is present. */
    val deadlineMillis: Long?
        get() = if (header.flags and RffiProtocol.FLAG_HAS_DEADLINE == 0) null else WireBytes.i64(body, 0)

    /** Application bytes exclude the deadline prefix. The frame keeps its private snapshot. */
    val content: ByteArray get() = if (deadlineMillis == null) payload else body.copyOfRange(8, body.size)

    internal fun copyPayloadInto(bytes: ByteArray) = body.copyInto(bytes, RffiProtocol.HEADER_BYTES)

    companion object {
        fun ask(callId: Int, operation: Int, payload: ByteArray, deadlineMillis: Long? = null): RffiFrame {
            val prefix = if (deadlineMillis == null) 0 else 8
            require(payload.size <= RffiProtocol.MAX_FRAME_BYTES - RffiProtocol.HEADER_BYTES - prefix)
            val flags = if (deadlineMillis == null) 0 else RffiProtocol.FLAG_HAS_DEADLINE
            val header = RffiHeader(RffiProtocol.KIND_ASK, flags, callId, operation, payload.size + prefix)
            if (deadlineMillis == null) return RffiFrame(header, payload)
            val bytes = ByteArray(header.payloadBytes)
            WireBytes.put64(bytes, 0, deadlineMillis)
            payload.copyInto(bytes, prefix)
            return RffiFrame(bytes, header)
        }

        internal fun fromDecoder(header: RffiHeader, payload: ByteArray): RffiFrame = RffiFrame(payload, header)
    }
}

class RffiFrameEncoder(private val maxFrameBytes: Int = RffiProtocol.MAX_FRAME_BYTES) {
    init {
        require(maxFrameBytes in RffiProtocol.HEADER_BYTES..RffiProtocol.MAX_FRAME_BYTES)
    }

    fun encode(frame: RffiFrame): ByteArray {
        val header = frame.header
        validateHeader(header, maxFrameBytes)
        val bytes = ByteArray(RffiProtocol.HEADER_BYTES + header.payloadBytes)
        Envelope.write(bytes, header)
        frame.copyPayloadInto(bytes)
        return bytes
    }
}

internal fun validateHeader(header: RffiHeader, maxFrameBytes: Int) {
    require(header.kind in RffiProtocol.KIND_ASK..RffiProtocol.KIND_GOAWAY) { "Unknown frame kind" }
    require(header.flags in 0..255) { "Invalid frame flags" }
    require(header.payloadBytes >= 0 && header.payloadBytes <= maxFrameBytes - RffiProtocol.HEADER_BYTES) {
        "Frame exceeds negotiated byte limit"
    }
    require(header.kind !in RffiProtocol.KIND_ASK..RffiProtocol.KIND_CREDIT || header.callId != 0) {
        "Call and stream frames require a nonzero call ID"
    }
    when (header.kind) {
        RffiProtocol.KIND_HANDSHAKE -> validateHandshake(header)

        RffiProtocol.KIND_CREDIT -> validateControl(header, Credit.BYTES)

        RffiProtocol.KIND_GOAWAY -> {
            require(header.callId == 0)
            validateControl(header, GoAway.BYTES)
        }

        else -> require(header.flags and RffiProtocol.FLAG_HAS_DEADLINE == 0 || header.payloadBytes >= 8)
    }
}

private fun validateHandshake(header: RffiHeader) {
    val maxHelloBytes = RffiProtocol.PREAUTH_FRAME_BYTES - RffiProtocol.HEADER_BYTES
    require(header.payloadBytes in Hello.HEADER_BYTES..maxHelloBytes)
    require(header.callId == 0 && header.opIdOrStatus == 0 && header.flags == 0)
}

private fun validateControl(header: RffiHeader, payloadBytes: Int) {
    require(header.payloadBytes == payloadBytes)
    require(header.opIdOrStatus == 0 && header.flags == 0)
}
