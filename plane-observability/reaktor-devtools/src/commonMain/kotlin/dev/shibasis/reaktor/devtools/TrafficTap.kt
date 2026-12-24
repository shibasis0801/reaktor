package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.portgraph.causal.CausalContext
import dev.shibasis.reaktor.service.Response
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.Next
import dev.shibasis.reaktor.service.contract.Position
import dev.shibasis.reaktor.service.contract.Side
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext

/**
 * Captures every boundary crossing the app makes through `reaktor-service`.
 *
 * This is where in-process capture beats a proxy outright. A mitm proxy needs a CA on the device
 * and the app's network-security configuration to cooperate, and certificate pinning defeats it
 * regardless; an interceptor sits above TLS entirely, so it sees the call whatever the transport
 * did afterwards. It also knows the operation, which no observer of bytes can recover.
 *
 * It stamps [DevToolsProtocol.CorrelationHeader] on the way out. That stamp is what lets bytes
 * seen elsewhere — by a proxy, by a server's own logs — be attributed back to this call.
 */
class TrafficTap(
    private val stream: FactStream,
    private val portKeyFor: (operation: String) -> String? = { null },
    private val newCorrelationId: () -> String = { Uuid.random().toString() },
    private val ffiStream: FactStream? = null,
) : Interceptor {
    override val position: Int get() = Position.Telemetry
    override val sides: Set<Side> get() = Clients

    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        if (!stream.enabled && ffiStream?.enabled != true) return next(exchange)

        val causal = currentCoroutineContext()[CausalContext]
        val correlationId = causal?.traceId ?: newCorrelationId()
        exchange.metadata[DevToolsProtocol.CorrelationHeader] = correlationId
        causal?.let { exchange.metadata[TraceParentHeader] = it.toTraceParent() }
        exchange.attributes[CorrelationAttribute] = correlationId
        val attributedPortKey = causal?.originPortKey ?: portKeyFor(exchange.subject)

        val start = DevToolsClock.nanos()
        val route = exchange.operation?.binding
        val transportName = (exchange.attributes[Link.TransportAttribute] as? String) ?: "http"
        val isFfiTransport = transportName.startsWith("ffi-")
        fun record(response: Any?, statusCode: Int?, failure: Throwable?) {
            val endNanos = DevToolsClock.nanos()
            if (isFfiTransport && ffiStream != null && ffiStream.enabled) {
                val tier = when (transportName) {
                    "ffi-inproc" -> "T1"
                    "ffi-shm", "ffi-uds" -> "T2"
                    else -> "T3"
                }
                val op = exchange.operation as? Call<*, *>
                val parts = exchange.subject.split('.', limit = 2)
                val svc = parts.getOrElse(0) { exchange.subject }
                val method = parts.getOrElse(1) { exchange.subject }
                ffiStream.emit { sequence, nanos ->
                    AgentFact.FfiCall(
                        sequence = sequence,
                        monotonicNanos = nanos,
                        opId = op?.opId?.toInt() ?: DevToolsRffi.fnv1a32(exchange.subject),
                        service = svc,
                        method = method,
                        localityTier = tier,
                        durationNanos = (endNanos - start).coerceAtLeast(0L),
                        statusCode = statusCode ?: if (failure == null) 0 else 500,
                        correlationId = correlationId,
                    )
                }
            }
            if (stream.enabled) {
                emit(
                    correlationId = correlationId,
                    operation = exchange.subject,
                    transport = if (isFfiTransport) transportName.uppercase() else "HTTP",
                    method = route?.method?.name,
                    path = route?.path ?: exchange.subject,
                    startNanos = start,
                    statusCode = (response as? Response)?.transportStatusCode?.code ?: statusCode,
                    responseBytes = (response as? Response)?.transportHeaders?.contentLength() ?: if (failure == null) -1 else 0,
                    failure = failure?.let { it.message ?: it::class.simpleName ?: "failed" },
                    cancelled = failure is CancellationException,
                    portKey = attributedPortKey,
                )
            }
        }
        try {
            return next(exchange).also { record(it, (exchange.operation as? Call<*, *>)?.status ?: 200, null) }
        } catch (failure: Throwable) {
            val answer = (failure as? CallFailure)?.answer
            record(answer, (failure as? CallFailure)?.status, failure.takeIf { answer == null })
            throw failure
        }
    }

    private fun emit(
        correlationId: String,
        operation: String,
        transport: String,
        method: String?,
        path: String,
        startNanos: Long,
        statusCode: Int?,
        responseBytes: Long,
        failure: String?,
        cancelled: Boolean,
        portKey: String?,
    ) {
        stream.emit { sequence, nanos ->
            AgentFact.Traffic(
                sequence = sequence,
                monotonicNanos = nanos,
                correlationId = correlationId,
                operation = operation,
                transport = transport,
                method = method,
                url = path.redactedUrl().masked(),
                requestBytes = -1,
                responseBytes = responseBytes,
                statusCode = statusCode,
                durationMillis = (nanos - startNanos) / 1_000_000,
                failure = failure?.redacted(),
                cancelled = cancelled,
                portKey = portKey,
            )
        }
    }

    private fun Map<String, String>.contentLength(): Long =
        entries.firstOrNull { it.key.equals("content-length", ignoreCase = true) }
            ?.value?.toLongOrNull() ?: -1

    companion object {
        /** Where the id is left for anything further down the same call to pick up. */
        const val CorrelationAttribute: String = "reaktor.devtools.correlation"
        const val TraceParentHeader: String = "traceparent"

        private val Clients = setOf(Side.Client)
    }
}
