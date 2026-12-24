package dev.shibasis.reaktor.remote.protocol

internal fun agreeOnHello(
    local: Hello,
    peer: Hello,
    required: List<ServiceContract> = local.contracts,
): Negotiated? {
    val version = RffiProtocol.PROTO_1_1
    if (version !in peer.protocols.protoMin..peer.protocols.protoMax) return null
    if (version !in local.protocols.protoMin..local.protocols.protoMax) return null
    if (peer.authScheme != local.authScheme) return null
    val contracts = peer.contracts.associateBy { it.serviceHash }
    if (local.contracts.any { offered ->
            contracts[offered.serviceHash]?.let { it.contractHash != offered.contractHash } == true
        }) return null
    if (!required.all { contracts[it.serviceHash]?.contractHash == it.contractHash }) return null
    return Negotiated(
        version,
        local.capabilities and peer.capabilities and Capability.KNOWN_MASK,
        local.limits.intersect(peer.limits),
        local.epoch,
    )
}

internal fun Negotiated.has(capability: Long): Boolean = capabilities and capability != 0L

internal fun Negotiated.allowsFlags(flags: Int): Boolean =
    flagRequirements.all { (flag, capability) -> flags and flag == 0 || has(capability) }

private val flagRequirements = listOf(
    RffiProtocol.FLAG_HAS_DEADLINE to Capability.DEADLINE,
    RffiProtocol.FLAG_RS_DELTA to Capability.RS_DELTA,
    RffiProtocol.FLAG_PIPELINED to Capability.PIPELINE2,
    RffiProtocol.FLAG_EXT to Capability.EXT,
)
