package dev.shibasis.reaktor.remote.protocol

/** RFFI/1.1 keeps the RFFI/1 16-byte little-endian envelope; HELLO selects the minor protocol. */
object RffiProtocol {
    const val VERSION = 1
    const val PROTO_1_1 = 0x0101
    const val HEADER_BYTES = 16
    const val PREAUTH_FRAME_BYTES = 4096
    const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    const val KIND_ASK = 1
    const val KIND_ANSWER = 2
    const val KIND_OPEN = 3
    const val KIND_ITEM = 4
    const val KIND_END = 5
    const val KIND_CANCEL = 6
    const val KIND_CREDIT = 7
    const val KIND_HANDSHAKE = 8
    const val KIND_PING = 9
    const val KIND_PONG = 10
    const val KIND_EVENT = 11
    const val KIND_GOAWAY = 12
    const val FLAG_PREVERIFIED = 0x01
    const val FLAG_RS_DELTA = 0x02
    const val FLAG_HAS_DEADLINE = 0x04
    const val FLAG_PIPELINED = 0x08
    const val FLAG_STRUCT_BLOCK = 0x10
    const val FLAG_NAMED_OP = 0x20
    const val FLAG_CLIENT_STREAM = 0x40
    const val FLAG_EXT = 0x80
    const val OK = 0
    const val OK_NOT_MODIFIED = 1
    const val ERR_REJECTED = 100
    const val ERR_UNKNOWN_OP = 101
    const val ERR_INVALID_ARG = 102
    const val ERR_PIPELINE_BROKEN = 103
    const val ERR_UNAUTHORIZED = 104
    const val ERR_COMPACTED = 105
    const val ERR_FENCED = 106
    const val ERR_UNAVAILABLE = 200
    const val ERR_CLOSED = 201
    const val ERR_BACKPRESSURED = 202
    const val ERR_DEADLINE_PRE_SEND = 203
    const val ERR_BUFFER_TOO_SMALL = 204
    const val ERR_OUTCOME_UNKNOWN = 300
    const val ERR_TIMEOUT = 301
    const val ERR_DISCONNECTED = 302
    const val ERR_CONTRACT_DRIFT = 400
    const val ERR_BAD_STRUCT_BLOCK = 401
    const val ERR_BAD_FRAME = 402
    const val RFFI_OP_LEAF = 1
}

object Capability {
    const val DEADLINE = 1L
    const val CANCEL_ANY = 1L shl 1
    const val CREDIT_BYTES = 1L shl 2
    const val PIPELINE2 = 1L shl 3
    const val RS_DELTA = 1L shl 4
    const val GOAWAY = 1L shl 5
    const val ERR_DETAIL = 1L shl 6
    const val EXT = 1L shl 7
    const val KNOWN_MASK = 255L
}
