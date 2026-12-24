package dev.shibasis.reaktor.ffi.contract

import dev.shibasis.reaktor.remote.contract.CodecIdentity
import dev.shibasis.reaktor.remote.contract.OperationDescriptor
import dev.shibasis.reaktor.remote.contract.OperationKind
import dev.shibasis.reaktor.remote.contract.Semantics
import dev.shibasis.reaktor.remote.contract.ServiceDescriptor
import dev.shibasis.reaktor.remote.protocol.Capability
import dev.shibasis.reaktor.service.contract.BidiStream
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.ClientStream
import dev.shibasis.reaktor.service.contract.Operation
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Stream

/** Export the complete binary surface. An unspecified codec or a different dispatch ID aborts the export. */
fun Service.rffiDescriptor(required: (Operation<*, *>) -> Long = { 0L }): ServiceDescriptor {
    if (channels.isNotEmpty()) throw UnsupportedOperationException("Channels have no RFD1 binary codec")
    val declared = operations
    val descriptor = ServiceDescriptor(id, version, declared.map { it.describe(required(it)) })
    for (operation in declared) {
        require(descriptor.operationId(operation.name).toUInt() == operation.opId) { "Operation identity drift" }
    }
    return descriptor
}

private fun Operation<*, *>.describe(required: Long): OperationDescriptor {
    val codecs = when (this) {
        is Call<*, *> -> requestBinary to responseBinary
        is Stream<*, *> -> requestBinary to responseBinary
        is ClientStream<*, *> -> requestBinary to responseBinary
        is BidiStream<*, *> -> requestBinary to responseBinary
    }
    val mask = if (this is Call<*, *> && deadline != null) required or Capability.DEADLINE else required
    return OperationDescriptor(
        name, OperationKind.valueOf(family.name), codecs.first.identity(), codecs.second.identity(),
        Semantics(effect.name, idempotency.name, mask),
    )
}

private fun BinaryCodec<*>?.identity(): CodecIdentity {
    requireNotNull(this) { "Missing binary codec" }
    return CodecIdentity(wireFormat, schemaDigest)
}
