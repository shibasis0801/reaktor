package dev.shibasis.reaktor.ffi.protocol

import dev.shibasis.reaktor.remote.protocol.RffiHeader as WireHeader
import dev.shibasis.reaktor.remote.wire.Envelope
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.ContractDrift
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.remote.protocol.RffiProtocol as RemoteProtocol

/**
 * Unified 16-byte RFFI/1 wire constants & status mapping shared identically with
 * C++23 `include/reaktor/ffi/RffiAbi.h` across Tier 1, Tier 2, and Tier 3.
 */
object RffiProtocol {
    const val MAGIC_LO: Int = Envelope.MAGIC_LO
    const val MAGIC_HI: Int = Envelope.MAGIC_HI
    const val VERSION: Int = RemoteProtocol.VERSION
    const val HEADER_BYTES: Int = RemoteProtocol.HEADER_BYTES
    const val PROMISE_REF_BYTES: Int = Envelope.PROMISE_REF_BYTES
    const val STRUCT_MAGIC: Int = 0x52535452 // "RSTR"
    const val RKSTRUCT_MAGIC_LO: Int = 0x54534B52 // "RKST"
    const val RKSTRUCT_MAGIC_HI: Int = 0x54435552 // "RUCT"

    // Frame kinds (low 4 bits of byte 2)
    const val KIND_ASK: Int = RemoteProtocol.KIND_ASK
    const val KIND_ANSWER: Int = RemoteProtocol.KIND_ANSWER
    const val KIND_OPEN: Int = RemoteProtocol.KIND_OPEN
    const val KIND_ITEM: Int = RemoteProtocol.KIND_ITEM
    const val KIND_END: Int = RemoteProtocol.KIND_END
    const val KIND_CANCEL: Int = RemoteProtocol.KIND_CANCEL
    const val KIND_CREDIT: Int = RemoteProtocol.KIND_CREDIT
    const val KIND_HANDSHAKE: Int = RemoteProtocol.KIND_HANDSHAKE
    const val KIND_PING: Int = RemoteProtocol.KIND_PING
    const val KIND_PONG: Int = RemoteProtocol.KIND_PONG
    const val KIND_EVENT: Int = RemoteProtocol.KIND_EVENT
    const val KIND_GOAWAY: Int = RemoteProtocol.KIND_GOAWAY

    // Frame flags (byte 3)
    const val FLAG_NONE: Int = 0x00
    const val FLAG_PREVERIFIED: Int = RemoteProtocol.FLAG_PREVERIFIED
    const val FLAG_RS_DELTA: Int = RemoteProtocol.FLAG_RS_DELTA
    const val FLAG_HAS_DEADLINE: Int = RemoteProtocol.FLAG_HAS_DEADLINE
    const val FLAG_PIPELINED: Int = RemoteProtocol.FLAG_PIPELINED
    const val FLAG_STRUCT_BLOCK: Int = RemoteProtocol.FLAG_STRUCT_BLOCK
    const val FLAG_NAMED_OP: Int = RemoteProtocol.FLAG_NAMED_OP
    const val FLAG_CLIENT_STREAM: Int = RemoteProtocol.FLAG_CLIENT_STREAM
    const val FLAG_CREDIT_FLOW: Int = Envelope.LEGACY_CREDIT_FLOW

    const val MAX_FRAME_PAYLOAD_BYTES: Int = 64 * 1024 * 1024
    val EMPTY_BYTES: ByteArray = ByteArray(0)

    // Bijective status codes (matching rffi_status_t)
    const val OK: Int = RemoteProtocol.OK
    const val OK_NOT_MODIFIED: Int = RemoteProtocol.OK_NOT_MODIFIED
    const val ERR_REJECTED: Int = RemoteProtocol.ERR_REJECTED
    const val ERR_UNKNOWN_OP: Int = RemoteProtocol.ERR_UNKNOWN_OP
    const val ERR_INVALID_ARG: Int = RemoteProtocol.ERR_INVALID_ARG
    const val ERR_PIPELINE_BROKEN: Int = RemoteProtocol.ERR_PIPELINE_BROKEN
    const val ERR_UNAUTHORIZED: Int = RemoteProtocol.ERR_UNAUTHORIZED
    const val ERR_COMPACTED: Int = RemoteProtocol.ERR_COMPACTED
    const val ERR_FENCED: Int = RemoteProtocol.ERR_FENCED
    const val RFFI_OP_LEAF: Int = RemoteProtocol.RFFI_OP_LEAF

    const val ERR_UNAVAILABLE: Int = RemoteProtocol.ERR_UNAVAILABLE
    const val ERR_CLOSED: Int = RemoteProtocol.ERR_CLOSED
    const val ERR_BACKPRESSURED: Int = RemoteProtocol.ERR_BACKPRESSURED
    const val ERR_DEADLINE_PRE_SEND: Int = RemoteProtocol.ERR_DEADLINE_PRE_SEND
    const val ERR_BUFFER_TOO_SMALL: Int = RemoteProtocol.ERR_BUFFER_TOO_SMALL

    const val ERR_OUTCOME_UNKNOWN: Int = RemoteProtocol.ERR_OUTCOME_UNKNOWN
    const val ERR_TIMEOUT: Int = RemoteProtocol.ERR_TIMEOUT
    const val ERR_DISCONNECTED: Int = RemoteProtocol.ERR_DISCONNECTED

    const val ERR_CONTRACT_DRIFT: Int = RemoteProtocol.ERR_CONTRACT_DRIFT
    const val ERR_BAD_STRUCT_BLOCK: Int = RemoteProtocol.ERR_BAD_STRUCT_BLOCK
    const val ERR_BAD_FRAME: Int = RemoteProtocol.ERR_BAD_FRAME

    fun packWord0(kind: Int, flags: Int = FLAG_NONE): Int = Envelope.word(kind, flags)

    fun isValidWord0(w0: Int): Boolean = Envelope.valid(w0)

    fun kindOf(w0: Int): Int = Envelope.kind(w0)

    fun flagsOf(w0: Int): Int = Envelope.flags(w0)

    fun writeHeader(
        dst: ByteArray,
        offset: Int,
        kind: Int,
        flags: Int,
        callId: Int,
        opIdOrStatus: Int,
        payloadLen: Int,
    ) {
        Envelope.write(dst, WireHeader(kind, flags, callId, opIdOrStatus, payloadLen), offset)
    }

    fun toCallFailure(status: Int, subject: String): CallFailure = when (status) {
        in 100..199 -> Rejected(
            status = when (status) {
                ERR_UNKNOWN_OP -> 404
                ERR_UNAUTHORIZED -> 403
                else -> 400
            },
            message = "$subject rejected (rffi status=$status)",
        )
        in 200..299 -> Unavailable(
            message = "$subject unavailable before execution (rffi status=$status)",
            status = if (status == ERR_DEADLINE_PRE_SEND) 504 else 503,
        )
        in 300..399 -> OutcomeUnknown("$subject outcome unknown (rffi status=$status)")
        else -> ContractDrift("$subject contract/wire drift (rffi status=$status)", 502)
    }

    fun getU16LE(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8)

    fun putU16LE(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    fun getI32LE(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8) or
            ((src[off + 2].toInt() and 0xFF) shl 16) or
            ((src[off + 3].toInt() and 0xFF) shl 24)

    fun putI32LE(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun getI64LE(src: ByteArray, off: Int): Long =
        (getI32LE(src, off).toLong() and 0xFFFFFFFFL) or
            ((getI32LE(src, off + 4).toLong() and 0xFFFFFFFFL) shl 32)

    fun putI64LE(dst: ByteArray, off: Int, v: Long) {
        putI32LE(dst, off, v.toInt())
        putI32LE(dst, off + 4, (v ushr 32).toInt())
    }

    fun encodeFrame(
        kind: Int,
        flags: Int = FLAG_NONE,
        correlationId: Int,
        opIdOrStatus: Int,
        payload: ByteArray = EMPTY_BYTES,
        payloadOff: Int = 0,
        payloadLen: Int = payload.size - payloadOff,
    ): ByteArray {
        require(payloadLen in 0..MAX_FRAME_PAYLOAD_BYTES) { "Invalid RFFI payload length: $payloadLen" }
        val out = ByteArray(HEADER_BYTES + payloadLen)
        writeHeader(out, 0, kind, flags, correlationId, opIdOrStatus, payloadLen)
        if (payloadLen > 0) payload.copyInto(out, HEADER_BYTES, payloadOff, payloadOff + payloadLen)
        return out
    }

    fun decodeHeader(src: ByteArray, offset: Int = 0): RffiHeader {
        if (offset < 0 || offset > src.size - HEADER_BYTES) {
            throw ContractDrift("Truncated RFFI header (${src.size - offset} bytes)", 502)
        }
        val w0 = getI32LE(src, offset)
        if (!isValidWord0(w0)) {
            throw ContractDrift("Invalid RFFI header word0=0x${w0.toUInt().toString(16)}", 502)
        }
        val correlationId = getI32LE(src, offset + 4)
        val opIdOrStatus = getI32LE(src, offset + 8)
        val payloadLen = getI32LE(src, offset + 12)
        if (payloadLen < 0 || payloadLen > MAX_FRAME_PAYLOAD_BYTES) {
            throw ContractDrift("Invalid RFFI payload length: $payloadLen", 502)
        }
        return RffiHeader(kindOf(w0), flagsOf(w0), correlationId, opIdOrStatus, payloadLen)
    }

    /**
     * Packs `[u16LE opNameLen][opNameUtf8][bodyBytes]` for frames tagged with [FLAG_NAMED_OP].
     */
    fun encodeNamedPayload(
        operation: String,
        body: ByteArray = EMPTY_BYTES,
        bodyOff: Int = 0,
        bodyLen: Int = body.size - bodyOff,
    ): ByteArray {
        val opBytes = operation.encodeToByteArray()
        require(opBytes.size <= 0xFFFF) { "RFFI operation name exceeds 65535 bytes: ${opBytes.size}" }
        val out = ByteArray(2 + opBytes.size + bodyLen)
        putU16LE(out, 0, opBytes.size)
        if (opBytes.isNotEmpty()) opBytes.copyInto(out, 2)
        if (bodyLen > 0) body.copyInto(out, 2 + opBytes.size, bodyOff, bodyOff + bodyLen)
        return out
    }

    /**
     * Unpacks `[u16LE opNameLen][opNameUtf8][bodyBytes]` from a [FLAG_NAMED_OP] frame payload.
     */
    fun decodeNamedPayload(
        payload: ByteArray,
        offset: Int = 0,
        length: Int = payload.size - offset,
    ): Pair<String, ByteArray> {
        if (length < 2 || offset < 0 || offset + length > payload.size) {
            throw ContractDrift("Truncated named RFFI payload ($length bytes)", 502)
        }
        val opLen = getU16LE(payload, offset)
        if (2 + opLen > length) {
            throw ContractDrift("Named RFFI opLen=$opLen exceeds payload length=$length", 502)
        }
        val opName = payload.decodeToString(offset + 2, offset + 2 + opLen)
        val bodyStart = offset + 2 + opLen
        val bodyEnd = offset + length
        val body = if (bodyStart == bodyEnd) EMPTY_BYTES else payload.copyOfRange(bodyStart, bodyEnd)
        return opName to body
    }

    /**
     * Fast zero-copy verifier for reaktor-struct Rev 4/4.1 binary blocks (identical to C++ verify_struct_block_fast).
     * Accepts both canonical Rev 4.1 `"RKSTRUCT"` blocks and compact `"RSTR"` leaf blocks.
     */
    fun verifyStructBlock(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        if (length !in 64..MAX_FRAME_PAYLOAD_BYTES || (length and 7) != 0 || offset !in 0..bytes.size - length) {
            return ERR_BAD_STRUCT_BLOCK
        }
        val m0 = getI32LE(bytes, offset)
        if (m0 == RKSTRUCT_MAGIC_LO && getI32LE(bytes, offset + 4) == RKSTRUCT_MAGIC_HI) {
            val major = getU16LE(bytes, offset + 8)
            val minor = getU16LE(bytes, offset + 10)
            if (major != 0 || minor > 1) return ERR_BAD_STRUCT_BLOCK
            val features = getI32LE(bytes, offset + 12)
            val supported = if (minor == 0) 1 else 5
            if ((features and supported.inv()) != 0) return ERR_BAD_STRUCT_BLOCK
            val imageLen = getI64LE(bytes, offset + 16)
            if (imageLen != length.toLong()) return ERR_BAD_STRUCT_BLOCK
            val shapeCount = getI32LE(bytes, offset + 40).toLong() and 0xFFFFFFFFL
            val shapeTableRef = getI32LE(bytes, offset + 44).toLong() and 0xFFFFFFFFL
            if (shapeCount > 65_535L) return ERR_BAD_STRUCT_BLOCK
            val table = shapeTableRef * 8L
            if (shapeCount == 0L) {
                if (table != 0L) return ERR_BAD_STRUCT_BLOCK
            } else if (table < 64L || table > imageLen || shapeCount > (imageLen - table) / 32L) {
                return ERR_BAD_STRUCT_BLOCK
            }
            return OK
        }
        if (m0 != STRUCT_MAGIC) return ERR_BAD_STRUCT_BLOCK
        val hdrBytes = (bytes[offset + 6].toInt() and 0xFF) or ((bytes[offset + 7].toInt() and 0xFF) shl 8)
        if (hdrBytes < 64 || (hdrBytes and 7) != 0 || hdrBytes > length) return ERR_BAD_STRUCT_BLOCK
        val totalBytes = getI32LE(bytes, offset + 12)
        if (totalBytes < hdrBytes || totalBytes > length || (totalBytes and 7) != 0) return ERR_BAD_STRUCT_BLOCK
        val shapeOff = getI32LE(bytes, offset + 16)
        val heapOff = getI32LE(bytes, offset + 24)
        if (shapeOff < hdrBytes || shapeOff > totalBytes || (shapeOff and 7) != 0) return ERR_BAD_STRUCT_BLOCK
        if (heapOff < shapeOff || heapOff > totalBytes || (heapOff and 7) != 0) return ERR_BAD_STRUCT_BLOCK
        return OK
    }

    /**
     * Builds a minimal valid 64-byte-header + 8-byte-aligned payload reaktor-struct Rev 4 block.
     */
    fun wrapStructBlock(schemaDigest: Long, payload: ByteArray, payloadOff: Int = 0, payloadLen: Int = payload.size): ByteArray {
        require(payloadLen in 0..MAX_FRAME_PAYLOAD_BYTES - 64 && payloadOff in 0..payload.size - payloadLen)
        val padded = (payloadLen + 7) and 7.inv()
        val total = 64 + padded
        val out = ByteArray(total)
        putI32LE(out, 0, STRUCT_MAGIC)
        out[4] = 4 // version = 4
        out[6] = 64 // header_bytes = 64
        putI32LE(out, 12, total)
        putI32LE(out, 16, 64)
        putI32LE(out, 24, 64)
        putI32LE(out, 32, payloadLen)
        putI64LE(out, 48, schemaDigest)
        if (payloadLen > 0) payload.copyInto(out, 64, payloadOff, payloadOff + payloadLen)
        return out
    }
}

data class RffiHeader(
    val kind: Int,
    val flags: Int,
    val correlationId: Int,
    val opIdOrStatus: Int,
    val payloadLen: Int,
)

class RffiFrame(
    val kind: Int,
    val flags: Int,
    val correlationId: Int,
    val opIdOrStatus: Int,
    val payload: ByteArray = RffiProtocol.EMPTY_BYTES,
) {
    val isNamedOp: Boolean get() = (flags and RffiProtocol.FLAG_NAMED_OP) != 0

    fun decodeNamed(): Pair<String, ByteArray> = RffiProtocol.decodeNamedPayload(payload)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RffiFrame) return false
        return kind == other.kind &&
            flags == other.flags &&
            correlationId == other.correlationId &&
            opIdOrStatus == other.opIdOrStatus &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var h = kind
        h = 31 * h + flags
        h = 31 * h + correlationId
        h = 31 * h + opIdOrStatus
        h = 31 * h + payload.contentHashCode()
        return h
    }

    override fun toString(): String =
        "RffiFrame(kind=$kind, flags=$flags, correlationId=$correlationId, opIdOrStatus=$opIdOrStatus, payloadLen=${payload.size})"
}

/**
 * Incremental streaming RFFI/1 binary frame decoder.
 *
 * Handles arbitrary chunk boundaries (1-byte splits, coalesced multi-frame packets) while
 * capping retained scratch capacity once drained so a single large frame never pins memory.
 */
class RffiFrameDecoder(
    private val maxPayloadBytes: Int = RffiProtocol.MAX_FRAME_PAYLOAD_BYTES,
) {
    private var buffer = ByteArray(INITIAL_CAPACITY)
    private var readPos = 0
    private var writePos = 0

    val bufferedBytes: Int get() = writePos - readPos

    fun feed(
        chunk: ByteArray,
        offset: Int = 0,
        length: Int = chunk.size - offset,
    ): List<RffiFrame> {
        if (length <= 0) return emptyList()
        val out = mutableListOf<RffiFrame>()
        feed(chunk, offset, length) { out.add(it) }
        return out
    }

    fun feed(
        chunk: ByteArray,
        offset: Int = 0,
        length: Int = chunk.size - offset,
        onFrame: (RffiFrame) -> Unit,
    ) {
        if (length <= 0) return
        require(offset >= 0 && offset + length <= chunk.size) {
            "Invalid chunk range offset=$offset length=$length size=${chunk.size}"
        }

        // Fast path: no buffered tail bytes — decode complete frames directly from incoming chunk.
        if (readPos == writePos) {
            var pos = offset
            val end = offset + length
            while (end - pos >= RffiProtocol.HEADER_BYTES) {
                val w0 = RffiProtocol.getI32LE(chunk, pos)
                if (!RffiProtocol.isValidWord0(w0)) {
                    throw ContractDrift("Invalid RFFI frame magic/version word0=0x${w0.toUInt().toString(16)}", 502)
                }
                val payloadLen = RffiProtocol.getI32LE(chunk, pos + 12)
                if (payloadLen < 0 || payloadLen > maxPayloadBytes) {
                    throw ContractDrift("Invalid RFFI payload length: $payloadLen", 502)
                }
                val frameBytes = RffiProtocol.HEADER_BYTES + payloadLen
                if (end - pos < frameBytes) break
                val correlationId = RffiProtocol.getI32LE(chunk, pos + 4)
                val opIdOrStatus = RffiProtocol.getI32LE(chunk, pos + 8)
                val payload = if (payloadLen == 0) {
                    RffiProtocol.EMPTY_BYTES
                } else {
                    chunk.copyOfRange(pos + RffiProtocol.HEADER_BYTES, pos + frameBytes)
                }
                onFrame(RffiFrame(RffiProtocol.kindOf(w0), RffiProtocol.flagsOf(w0), correlationId, opIdOrStatus, payload))
                pos += frameBytes
            }
            val remaining = end - pos
            if (remaining > 0) {
                append(chunk, pos, remaining)
            }
            return
        }

        append(chunk, offset, length)
        drain(onFrame)
    }

    fun reset() {
        readPos = 0
        writePos = 0
        if (buffer.size > SHRINK_THRESHOLD) {
            buffer = ByteArray(INITIAL_CAPACITY)
        }
    }

    private fun append(src: ByteArray, offset: Int, length: Int) {
        val available = writePos - readPos
        val needed = available + length
        if (needed > buffer.size) {
            var cap = buffer.size
            while (cap < needed) cap = cap * 2
            val next = ByteArray(cap)
            if (available > 0) buffer.copyInto(next, 0, readPos, writePos)
            buffer = next
            readPos = 0
            writePos = available
        } else if (writePos + length > buffer.size) {
            if (available > 0) buffer.copyInto(buffer, 0, readPos, writePos)
            readPos = 0
            writePos = available
        }
        src.copyInto(buffer, writePos, offset, offset + length)
        writePos += length
    }

    private fun drain(onFrame: (RffiFrame) -> Unit) {
        while (writePos - readPos >= RffiProtocol.HEADER_BYTES) {
            val w0 = RffiProtocol.getI32LE(buffer, readPos)
            if (!RffiProtocol.isValidWord0(w0)) {
                reset()
                throw ContractDrift("Invalid RFFI frame magic/version word0=0x${w0.toUInt().toString(16)}", 502)
            }
            val payloadLen = RffiProtocol.getI32LE(buffer, readPos + 12)
            if (payloadLen < 0 || payloadLen > maxPayloadBytes) {
                reset()
                throw ContractDrift("Invalid RFFI payload length: $payloadLen", 502)
            }
            val frameBytes = RffiProtocol.HEADER_BYTES + payloadLen
            if (writePos - readPos < frameBytes) break
            val correlationId = RffiProtocol.getI32LE(buffer, readPos + 4)
            val opIdOrStatus = RffiProtocol.getI32LE(buffer, readPos + 8)
            val payload = if (payloadLen == 0) {
                RffiProtocol.EMPTY_BYTES
            } else {
                buffer.copyOfRange(readPos + RffiProtocol.HEADER_BYTES, readPos + frameBytes)
            }
            readPos += frameBytes
            onFrame(RffiFrame(RffiProtocol.kindOf(w0), RffiProtocol.flagsOf(w0), correlationId, opIdOrStatus, payload))
        }
        if (readPos == writePos) {
            reset()
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 4096
        const val SHRINK_THRESHOLD = 262_144
    }
}
