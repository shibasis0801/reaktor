package dev.shibasis.reaktor.devtools.wire

import dev.shibasis.reaktor.devtools.DevToolsRffi
import dev.shibasis.reaktor.devtools.DevToolsRffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.wire.Envelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProfileConformanceTest {
    @Test
    fun acknowledgementRequiresTheRightVersionAndCannotInventDeltas() {
        val offer = DevToolsRffiFrame(8, DevToolsRffi.FLAG_STRUCT_BLOCK, 0, 1)
        assertEquals(16, DevToolsRffi.negotiate(offer))
        assertNull(DevToolsRffi.negotiate(offer.copy(opIdOrStatus = 2)))
        assertNull(DevToolsRffi.negotiate(offer.copy(kind = 2)))
        assertNull(DevToolsRffi.negotiate(offer.copy(callId = 1)))
        assertEquals(RffiProtocol.ERR_UNAUTHORIZED, DevToolsRffi.ERR_UNAUTHORIZED)
        assertEquals(Envelope.operationId("δ/😀"), DevToolsRffi.opIdForService("δ/😀"))
        val bytes = offer.encode()
        assertEquals(offer, DevToolsRffiFrame.decode(bytes))
        assertNull(DevToolsRffiFrame.decode(bytes + 1.toByte()))
        assertNull(DevToolsRffiFrame.decode(bytes, Int.MAX_VALUE, 16))
        assertNull(DevToolsRffi.decodeNamedCall(DevToolsRffi.encodeNamedCall("a", byteArrayOf()) + 0.toByte()))
    }
}
