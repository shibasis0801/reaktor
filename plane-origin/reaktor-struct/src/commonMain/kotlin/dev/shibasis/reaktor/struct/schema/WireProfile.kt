package dev.shibasis.reaktor.struct.schema

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier

/** The previous minor shares the row format and supports the digest only. */
data class WireOffer(
    val major: Int = StructSpec.MAJOR_VERSION,
    val minor: Int = StructSpec.MINOR_VERSION,
    val supported: Int = StructSpec.FEAT_KNOWN_MASK,
    val required: Int = StructSpec.FEAT_CANONICAL_DIGEST,
) {
    fun negotiate(peer: WireOffer): WireProfile? {
        if (major != StructSpec.MAJOR_VERSION || major != peer.major) return null
        val version = minOf(minor, peer.minor, StructSpec.MINOR_VERSION)
        if (!supportedMinor(version)) return null
        val selected = supported and peer.supported and availableFeatures(version)
        val mandatory = required or peer.required
        return if (mandatory and selected == mandatory) WireProfile(version, selected) else null
    }
}

internal fun supportedMinor(minor: Int): Boolean = minor in StructSpec.MINOR_VERSION - 1..StructSpec.MINOR_VERSION

internal fun availableFeatures(minor: Int): Int =
    if (minor == StructSpec.MINOR_VERSION) StructSpec.FEAT_KNOWN_MASK else StructSpec.FEAT_CANONICAL_DIGEST

/** Admission binds the image to the agreed profile, including optional features selected by both peers. */
class WireProfile internal constructor(val minor: Int, val features: Int) {
    init {
        require(supportedMinor(minor) && features and availableFeatures(minor).inv() == 0)
    }

    fun builder(): BlockBuilder = BlockBuilder(features).also {
        LittleEndianOps.putU16(it.rawBuffer, StructSpec.HDR_OFF_MINOR, minor)
    }

    fun accepts(image: ByteArray, limits: RsLimits = RsLimits()): Boolean =
        image.size >= StructSpec.HDR_SIZE_BYTES &&
            LittleEndianOps.getU16(image, StructSpec.HDR_OFF_MINOR) == minor &&
            LittleEndianOps.getI32(image, StructSpec.HDR_OFF_FEATURES) == features &&
            BlockVerifier.verifyOwned(image, limits, features and StructSpec.FEAT_CANONICAL_DIGEST != 0).ok
}
