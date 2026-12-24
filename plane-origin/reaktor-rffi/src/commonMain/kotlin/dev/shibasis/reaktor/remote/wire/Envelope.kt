package dev.shibasis.reaktor.remote.wire

import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.WireBytes

/** RFFI/1 and 1.1 share the envelope. Each negotiated profile validates its own payload and flag semantics. */
object Envelope {
    const val MAGIC_LO = 0x52
    const val MAGIC_HI = 0x46
    const val LEGACY_CREDIT_FLOW = 0x80
    const val PROMISE_REF_BYTES = 8
    private const val PREFIX = MAGIC_LO or (MAGIC_HI shl 8) or (RffiProtocol.VERSION shl 20)

    fun word(kind: Int, flags: Int): Int {
        require(kind in 0..15 && flags in 0..255)
        return PREFIX or (kind shl 16) or (flags shl 24)
    }

    fun valid(value: Int): Boolean = value and 0x00F0FFFF == PREFIX

    fun kind(value: Int): Int = (value ushr 16) and 15

    fun flags(value: Int): Int = value ushr 24

    fun write(bytes: ByteArray, header: RffiHeader, offset: Int = 0) {
        WireBytes.checkRange(bytes, offset, RffiProtocol.HEADER_BYTES)
        require(header.payloadBytes >= 0)
        WireBytes.put32(bytes, offset, word(header.kind, header.flags))
        WireBytes.put32(bytes, offset + 4, header.callId)
        WireBytes.put32(bytes, offset + 8, header.opIdOrStatus)
        WireBytes.put32(bytes, offset + 12, header.payloadBytes)
    }

    fun read(bytes: ByteArray, offset: Int = 0): RffiHeader {
        WireBytes.checkRange(bytes, offset, RffiProtocol.HEADER_BYTES)
        val word = WireBytes.i32(bytes, offset)
        require(valid(word)) { "Invalid RFFI magic or version" }
        val size = WireBytes.i32(bytes, offset + 12)
        require(size >= 0)
        return RffiHeader(
            kind(word), flags(word), WireBytes.i32(bytes, offset + 4), WireBytes.i32(bytes, offset + 8), size,
        )
    }

    /** FNV-1a over UTF-8 bytes, including non-ASCII operation names. */
    fun operationId(name: String): Int {
        var hash = 0x811C9DC5.toInt()
        for (byte in name.encodeToByteArray(throwOnInvalidSequence = true)) {
            hash = (hash xor (byte.toInt() and 255)) * 0x01000193
        }
        return hash
    }

    /** A byte range in the legacy ABI. Structured field selection belongs to PIPELINE2. */
    class Parent internal constructor(val id: Int, private val offset: Int, private val length: Int) {
        fun select(bytes: ByteArray): ByteArray? = when {
            offset == 0xFFFF || length == 0 -> bytes
            offset > bytes.size - length -> null
            else -> bytes.copyOfRange(offset, offset + length)
        }
    }

    fun parent(payload: ByteArray): Parent? {
        if (payload.size != PROMISE_REF_BYTES) return null
        val id = WireBytes.i32(payload, 0)
        if (id == 0) return null
        return Parent(id, WireBytes.u16(payload, 4), WireBytes.u16(payload, 6))
    }

    /** Canonical encoding of the whole parent answer. */
    fun wholeParent(callId: Int): ByteArray {
        require(callId != 0)
        return ByteArray(PROMISE_REF_BYTES).also {
            WireBytes.put32(it, 0, callId)
            WireBytes.put16(it, 4, 0xFFFF)
        }
    }

    fun wholeParentId(payload: ByteArray): Int? {
        if (payload.size != PROMISE_REF_BYTES || WireBytes.i32(payload, 4) != 0xFFFF) return null
        return WireBytes.i32(payload, 0).takeUnless { it == 0 }
    }
}
