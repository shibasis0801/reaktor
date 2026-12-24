package dev.shibasis.reaktor.remote.protocol

enum class AuthScheme(val code: Int) {
    PEER_CRED(1),
    BEARER_TLS(2),
    DEVICE_KEY(3),
    MTLS(4),
}

data class ProtocolRange(val protoMin: Int = RffiProtocol.PROTO_1_1, val protoMax: Int = RffiProtocol.PROTO_1_1) {
    init {
        require(protoMin in 0..65535 && protoMax in protoMin..65535)
    }
}

data class SessionLimits(
    val maxFrameBytes: Int = RffiProtocol.MAX_FRAME_BYTES,
    val streamWindowBytes: Int = 256 * 1024,
    val streamWindowItems: Int = 64,
    val maxStreams: Int = 64,
) {
    init {
        require(maxFrameBytes in 64..RffiProtocol.MAX_FRAME_BYTES)
        require(streamWindowBytes in 1..RffiProtocol.MAX_FRAME_BYTES)
        require(streamWindowItems in 1..65535 && maxStreams in 1..65535)
    }

    fun intersect(other: SessionLimits): SessionLimits = SessionLimits(
        minOf(maxFrameBytes, other.maxFrameBytes), minOf(streamWindowBytes, other.streamWindowBytes),
        minOf(streamWindowItems, other.streamWindowItems), minOf(maxStreams, other.maxStreams),
    )
}

data class ServiceContract(val serviceHash: Long, val contractHash: Long)

/** Contract hashes are sorted by unsigned service identity, preventing duplicate or ambiguous negotiation. */
class Hello(
    val protocols: ProtocolRange = ProtocolRange(),
    val capabilities: Long = Capability.KNOWN_MASK,
    val limits: SessionLimits = SessionLimits(),
    val epoch: Long = 0,
    val authScheme: AuthScheme = AuthScheme.PEER_CRED,
    contracts: List<ServiceContract> = emptyList(),
) {
    private val serviceContracts: List<ServiceContract> = contracts.toList()
    val contracts: List<ServiceContract> get() = serviceContracts.toList()

    init {
        require(serviceContracts.size <= (MAX_PAYLOAD - HEADER_BYTES) / CONTRACT_BYTES)
        require(serviceContracts.zipWithNext().all { (a, b) -> a.serviceHash.toULong() < b.serviceHash.toULong() })
    }

    fun encode(): ByteArray {
        val bytes = ByteArray(HEADER_BYTES + serviceContracts.size * CONTRACT_BYTES)
        magic.copyInto(bytes)
        WireBytes.put16(bytes, 4, 1)
        WireBytes.put16(bytes, 6, HEADER_BYTES)
        WireBytes.put16(bytes, 8, protocols.protoMin)
        WireBytes.put16(bytes, 10, protocols.protoMax)
        WireBytes.put32(bytes, 12, authScheme.code)
        WireBytes.put64(bytes, 16, capabilities)
        encodeLimits(bytes)
        WireBytes.put64(bytes, 40, epoch)
        WireBytes.put32(bytes, 48, serviceContracts.size)
        serviceContracts.forEachIndexed { index, contract ->
            val offset = HEADER_BYTES + index * CONTRACT_BYTES
            WireBytes.put64(bytes, offset, contract.serviceHash)
            WireBytes.put64(bytes, offset + 8, contract.contractHash)
        }
        return bytes
    }

    private fun encodeLimits(bytes: ByteArray) {
        WireBytes.put32(bytes, 24, limits.maxFrameBytes)
        WireBytes.put32(bytes, 28, limits.streamWindowBytes)
        WireBytes.put32(bytes, 32, limits.streamWindowItems)
        WireBytes.put32(bytes, 36, limits.maxStreams)
    }

    companion object {
        internal const val HEADER_BYTES = 64
        private const val CONTRACT_BYTES = 16
        private const val MAX_PAYLOAD = RffiProtocol.PREAUTH_FRAME_BYTES - RffiProtocol.HEADER_BYTES
        private val magic = "RFH1".encodeToByteArray()

        fun decode(bytes: ByteArray): Hello {
            require(bytes.size in HEADER_BYTES..MAX_PAYLOAD)
            require(magic.indices.all { bytes[it] == magic[it] })
            require(WireBytes.u16(bytes, 4) == 1 && WireBytes.u16(bytes, 6) == HEADER_BYTES)
            require((52 until HEADER_BYTES).all { bytes[it] == 0.toByte() })
            val count = WireBytes.u32(bytes, 48)
            require(HEADER_BYTES + count * CONTRACT_BYTES == bytes.size.toLong())
            val auth = requireNotNull(AuthScheme.entries.find { it.code == WireBytes.i32(bytes, 12) })
            return Hello(
                ProtocolRange(WireBytes.u16(bytes, 8), WireBytes.u16(bytes, 10)),
                WireBytes.i64(bytes, 16),
                decodeLimits(bytes),
                WireBytes.i64(bytes, 40),
                auth,
                List(count.toInt()) { index ->
                    val offset = HEADER_BYTES + index * CONTRACT_BYTES
                    ServiceContract(WireBytes.i64(bytes, offset), WireBytes.i64(bytes, offset + 8))
                },
            )
        }

        private fun decodeLimits(bytes: ByteArray): SessionLimits = SessionLimits(
            WireBytes.i32(bytes, 24),
            WireBytes.i32(bytes, 28),
            WireBytes.i32(bytes, 32),
            WireBytes.i32(bytes, 36),
        )
    }
}
