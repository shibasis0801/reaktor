package dev.shibasis.reaktor.ffi.contract

import dev.shibasis.reaktor.remote.contract.ServiceDescriptor
import dev.shibasis.reaktor.remote.protocol.Capability
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class DescriptorExportTest {
    private class Binary : Service("wire.probe", 3) {
        override val wire: Wire get() = Wire.Binary
        val echo by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
        val timed by binaryCall(
            RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly, deadline = 1.seconds,
        )
    }

    private class WithChannel : Service("mixed") {
        val echo by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec)
        val notices = topic<String>("notices")
    }

    private class Text : Service("text") {
        val greet by call<String, String>()
    }

    @Test
    fun exportUsesRealDispatchAndBinaryCodecMetadata() {
        val service = Binary()
        val descriptor = service.rffiDescriptor()
        val timed = descriptor.operation(service.timed.opId.toInt())
        assertEquals(Capability.DEADLINE, timed.semantics.requiredCapabilities)
        val extended = service.rffiDescriptor { Long.MIN_VALUE }
        assertEquals(
            Long.MIN_VALUE or Capability.DEADLINE,
            extended.operation(service.timed.opId.toInt()).semantics.requiredCapabilities,
        )
        assertEquals(0x05abc90fu, service.echo.opId)
        assertEquals(0x2c49abb9u, service.timed.opId)
        val operation = descriptor.operation(service.echo.opId.toInt())
        assertEquals(RawBytesBinaryCodec.schemaDigest, operation.request.digest)
        assertEquals(RawBytesBinaryCodec.wireFormat, operation.response.format)
        assertEquals("ReadOnly", operation.semantics.effect)
        assertEquals(descriptor.contract, ServiceDescriptor.parse(descriptor.canonical).contract)
        assertFalse(descriptor.operation(service.timed.opId.toInt()).supportsUnary)
        assertFailsWith<IllegalArgumentException> { Text().rffiDescriptor() }
        assertFailsWith<UnsupportedOperationException> { WithChannel().rffiDescriptor() }
    }
}
