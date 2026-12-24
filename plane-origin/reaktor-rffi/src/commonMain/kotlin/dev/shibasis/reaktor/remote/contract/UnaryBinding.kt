package dev.shibasis.reaktor.remote.contract

import dev.shibasis.reaktor.remote.protocol.AuthScheme
import dev.shibasis.reaktor.remote.protocol.Hello
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiFrameEncoder
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import dev.shibasis.reaktor.remote.protocol.SessionEpochFence
import dev.shibasis.reaktor.remote.protocol.SessionLimits
import dev.shibasis.reaktor.remote.protocol.SessionPhase
import dev.shibasis.reaktor.remote.wire.Envelope

class RemoteFailure(val status: UInt) : Exception("RFFI status $status")

/** Single-frame, opaque payloads. No streaming, extension flags, implicit retries or inferred codecs. */
class UnaryBinding internal constructor(private val service: ServiceDescriptor, private val limit: Int) {
    init {
        require(limit in 64..RffiProtocol.MAX_FRAME_BYTES)
    }

    fun request(op: Int, call: Int, payload: ByteArray): ByteArray {
        requireUnary(op)
        return encode(RffiProtocol.KIND_ASK, call, op, payload)
    }

    fun readRequest(op: Int, call: Int, frame: ByteArray): ByteArray {
        requireUnary(op)
        require(checkFrame(frame, RffiProtocol.KIND_ASK, call) == op)
        return frame.copyOfRange(RffiProtocol.HEADER_BYTES, frame.size)
    }

    fun answer(call: Int, payload: ByteArray): ByteArray = encode(RffiProtocol.KIND_ANSWER, call, 0, payload)

    fun readAnswer(call: Int, frame: ByteArray): ByteArray {
        val status = checkFrame(frame, RffiProtocol.KIND_ANSWER, call)
        if (status != 0) throw RemoteFailure(status.toUInt())
        return frame.copyOfRange(RffiProtocol.HEADER_BYTES, frame.size)
    }

    private fun requireUnary(op: Int) {
        if (!service.operation(op).supportsUnary) throw UnsupportedOperationException("Unsupported RFFI operation")
    }

    private fun checkFrame(bytes: ByteArray, kind: Int, call: Int): Int {
        require(bytes.size in RffiProtocol.HEADER_BYTES..limit && call != 0)
        val header = Envelope.read(bytes)
        require(header.kind == kind && header.flags == 0 && header.callId == call)
        require(header.payloadBytes == bytes.size - RffiProtocol.HEADER_BYTES)
        return header.opIdOrStatus
    }

    private fun encode(kind: Int, call: Int, value: Int, payload: ByteArray): ByteArray {
        require(call != 0 && payload.size <= limit - RffiProtocol.HEADER_BYTES)
        val header = RffiHeader(kind, 0, call, value, payload.size)
        return RffiFrameEncoder(limit).encode(RffiFrame(header, payload))
    }
}

/** The required HELLO entry is checked before authentication. Session admission also fences duplicate call IDs. */
class ContractSession(
    private val service: ServiceDescriptor,
    authScheme: AuthScheme,
    epoch: Long,
    limits: SessionLimits = SessionLimits(),
    epochFence: SessionEpochFence = SessionEpochFence(),
) {
    val session = RffiSession(
        Hello(
            capabilities = 0L, limits = limits, epoch = epoch, authScheme = authScheme,
            contracts = listOf(service.contract),
        ),
        epochFence = epochFence,
    )

    fun begin(op: Int, call: Int, payload: ByteArray): ByteArray {
        check(session.phase == SessionPhase.ACTIVE)
        val binding = service.bind(service.contract, checkNotNull(session.negotiated).limits.maxFrameBytes)
        val frame = binding.request(op, call, payload)
        check(session.beginCall(call)) { "RFFI call unavailable, duplicate or fenced" }
        return frame
    }
}
