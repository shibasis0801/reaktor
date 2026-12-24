package dev.shibasis.reaktor.remote.contract

import dev.shibasis.reaktor.remote.protocol.ServiceContract
import dev.shibasis.reaktor.remote.wire.Envelope

enum class OperationKind { Call, Stream, ClientStream, BidiStream, Publish, Deliver }

data class CodecIdentity(val format: Int, val digest: Long) {
    init {
        require(format != 0 && digest != 0L) { "A binary codec needs a concrete format and schema identity" }
    }

    internal fun canonical(): String = format.hex() + "/" + digest.hex()
}

data class Semantics(val effect: String, val idempotency: String, val requiredCapabilities: Long = 0) {
    init {
        require(effect.matches(Regex("[A-Za-z][A-Za-z0-9]{0,63}")))
        require(idempotency in setOf("None", "Natural", "Keyed"))
    }
}

data class OperationDescriptor(
    val name: String,
    val kind: OperationKind,
    val request: CodecIdentity,
    val response: CodecIdentity,
    val semantics: Semantics,
) {
    init {
        requireName(name)
    }

    val supportsUnary: Boolean get() = kind == OperationKind.Call && semantics.requiredCapabilities == 0L

    internal fun row(id: Int): String = listOf(
        id.hex(), name, kind.name, request.canonical(), response.canonical(),
        semantics.effect, semantics.idempotency, semantics.requiredCapabilities.hex(),
    ).joinToString("\t")
}

/** RFD1 is canonical UTF-8 with unsigned operation order, fixed-width lowercase hex and final LF. */
class ServiceDescriptor(val service: String, val version: Int, operations: List<OperationDescriptor>) {
    private val identity = "$service@$version"
    private val indexed: Map<Int, OperationDescriptor>
    val operations: List<OperationDescriptor> get() = indexed.values.toList()
    val canonical: String
    val contract: ServiceContract

    init {
        requireName(service)
        require(version > 0 && operations.size in 1..65535)
        val sorted = operations.map { operationId(it.name) to it }.sortedBy { it.first.toUInt() }
        indexed = sorted.toMap()
        require(indexed.size == operations.size) { "Duplicate operation or FNV-1a collision" }
        canonical = buildString {
            append("RFD1\t$service\t$version\n")
            for ((id, operation) in sorted) append(operation.row(id)).append('\n')
        }
        contract = ServiceContract(digest(identity), digest(canonical))
    }

    fun operationId(name: String): Int {
        requireName(name)
        return Envelope.operationId("$identity/$name")
    }

    fun operation(id: Int): OperationDescriptor =
        indexed[id] ?: throw UnsupportedOperationException("Unknown operation")

    fun bind(peer: ServiceContract, maxFrameBytes: Int): UnaryBinding {
        require(peer == contract) { "RFFI service contract drift" }
        return UnaryBinding(this, maxFrameBytes)
    }

    companion object {
        /** Verifies wire IDs by re-encoding, so malformed, unsorted and aliased rows cannot be imported. */
        fun parse(canonical: String): ServiceDescriptor {
            require(canonical.endsWith('\n'))
            val rows = canonical.dropLast(1).split('\n')
            val header = rows.first().split('\t')
            require(header.size == 3 && header.first() == "RFD1")
            val descriptor = ServiceDescriptor(header[1], header[2].toInt(), rows.drop(1).map(::parseRow))
            require(descriptor.canonical == canonical) { "Noncanonical service descriptor" }
            return descriptor
        }

        private fun parseRow(row: String): OperationDescriptor {
            val parts = row.split('\t')
            require(parts.size == 8)
            return OperationDescriptor(
                parts[1], OperationKind.valueOf(parts[2]), codec(parts[3]), codec(parts[4]),
                Semantics(parts[5], parts[6], parts[7].toULong(16).toLong()),
            )
        }

        private fun codec(text: String): CodecIdentity {
            require(text.length == 25 && text[8] == '/')
            return CodecIdentity(text.take(8).toUInt(16).toInt(), text.takeLast(16).toULong(16).toLong())
        }
    }
}

private fun requireName(value: String) {
    require(value.encodeToByteArray(throwOnInvalidSequence = true).size in 1..255)
    require(value.none { it.code <= 32 || it.code == 127 || it == '/' || it == '@' })
}

private fun digest(value: String): Long {
    var hash = 0xcbf29ce484222325uL.toLong()
    for (byte in value.encodeToByteArray()) hash = (hash xor (byte.toLong() and 255L)) * 1099511628211L
    return hash
}

private fun Int.hex() = toUInt().toString(16).padStart(8, '0')
private fun Long.hex() = toULong().toString(16).padStart(16, '0')
