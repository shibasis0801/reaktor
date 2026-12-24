package dev.shibasis.reaktor.struct.delta

import dev.shibasis.reaktor.remote.protocol.Capability
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import dev.shibasis.reaktor.remote.protocol.SessionEvent
import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.BlockTemplate
import dev.shibasis.reaktor.struct.VerifiedImage
import dev.shibasis.reaktor.struct.crypto.ChunkDigest
import dev.shibasis.reaktor.struct.schema.RsLimits

/** Single-owner RFH1 stream. Only an admitted ITEM may replace the retained receive image. */
class BlockStream(
    private val session: RffiSession,
    private val callId: Int,
    private val rootShapeId: Int,
    private val limits: RsLimits = RsLimits(),
) {
    private val settings = requireNotNull(session.negotiated)
    private val payloadLimit = settings.limits.maxFrameBytes - RffiProtocol.HEADER_BYTES
    private val variable = settings.protocol == RffiProtocol.PROTO_1_1 &&
        settings.capabilities and Capability.RS_DELTA != 0L

    var retained: VerifiedImage? = null
        private set

    /** Pass only a peer-confirmed base. Omit it to resynchronize. Null means no send credit. */
    fun item(next: VerifiedImage, base: VerifiedImage? = null): RffiFrame? {
        val window = checkNotNull(session.sendWindow(callId)) { "Stream is closed or fenced" }
        require(next.rootShapeId == rootShapeId && next.validForRemote(limits))
        if (window.availableItems == 0 || window.availableBytes == 0) return null
        val delta = if (variable && base?.rootShapeId == rootShapeId && base.imageLength <= limits.maxBytes) {
            base.diffTo(next)?.encode()
        } else {
            null
        }
        val size = delta?.size ?: next.imageLength
        require(size <= payloadLimit && size <= window.byteLimit) { "Block exceeds negotiated item limit" }
        val flags = if (delta == null) FULL else PATCH
        val header = RffiHeader(RffiProtocol.KIND_ITEM, flags, callId, RffiProtocol.OK, size)
        if (!window.tryConsume(size)) return null
        return if (delta == null) next.fullFrame(header) else RffiFrame(header, delta)
    }

    /** Feed only frames delivered by this session. A rejection leaves the last good image available for retry. */
    fun accept(event: SessionEvent.Frame): VerifiedImage? = accept(event) { it }

    /** Domain validation, such as a layer's membership and row checks, must also succeed before publication. */
    fun <T : Any> accept(event: SessionEvent.Frame, validate: (VerifiedImage) -> T?): T? {
        val frame = event.frame
        val header = frame.header
        if (header.kind != RffiProtocol.KIND_ITEM || header.callId != callId) return null
        if (header.opIdOrStatus != RffiProtocol.OK || header.payloadBytes > payloadLimit) return null
        if (session.sendWindow(callId) == null) return null
        val candidate = when (header.flags) {
            FULL -> admit(frame.payload)
            PATCH -> if (variable) apply(frame.payload) else null
            else -> null
        } ?: return null
        val value = validate(candidate) ?: return null
        retained = candidate
        return value
    }

    private fun admit(bytes: ByteArray): VerifiedImage? =
        BlockTemplate.admitOwned(bytes, rootShapeId, Admission.REMOTE, limits) { ChunkDigest.compute(bytes) }

    private fun apply(bytes: ByteArray): VerifiedImage? = try {
        retained?.patched(RsDelta.decodeV2(bytes, limits), limits)
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val FULL = RffiProtocol.FLAG_STRUCT_BLOCK
        const val PATCH = FULL or RffiProtocol.FLAG_RS_DELTA
    }
}
