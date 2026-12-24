package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.portgraph.Unique
import dev.shibasis.reaktor.portgraph.attach.Attachable
import dev.shibasis.reaktor.portgraph.causal.CausalContext
import dev.shibasis.reaktor.portgraph.port.PortEvent
import dev.shibasis.reaktor.portgraph.port.PortEventListener
import dev.shibasis.reaktor.portgraph.port.PortInterceptor
import dev.shibasis.reaktor.portgraph.port.PortInvocation
import dev.shibasis.reaktor.portgraph.port.PortCapability
import dev.shibasis.reaktor.portgraph.port.addInterceptor
import dev.shibasis.reaktor.portgraph.port.removeInterceptor
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * Records calls crossing a port.
 *
 * This is the whole reason the agent sees meaning rather than bytes: an out-of-process tool can
 * observe a socket, but only something inside the process knows which port issued the call, what
 * contract it declared and which causal chain it belongs to.
 *
 * Installed as a K1 [PortInterceptor] on the ports worth watching rather than on all of them —
 * an unattached port stays at one volatile read, which is the cost the kernel promises.
 */
class GraphTap(private val stream: FactStream, private val watches: PortWatches? = null) : PortInterceptor {

    override fun intercept(invocation: PortInvocation, proceed: () -> Any?): Any? {
        if (!stream.enabled) return proceed()
        val start = DevToolsClock.nanos()
        return try {
            proceed().also { result -> record(invocation, start, null, result) }
        } catch (failure: Throwable) {
            record(invocation, start, failure)
            throw failure
        }
    }

    override suspend fun interceptSuspend(invocation: PortInvocation, proceed: suspend () -> Any?): Any? {
        if (!stream.enabled) return proceed()
        val port = invocation.port
        val nodeId = (port.owner as? Unique)?.id?.toString()
        val parentCausal = currentCoroutineContext()[CausalContext]
        val causal = parentCausal?.child(nodeId = nodeId, portKey = port.key.key)
            ?: CausalContext(originNodeId = nodeId, originPortKey = port.key.key)
        val start = DevToolsClock.nanos()
        var capturedFailure: Throwable? = null
        val result = try {
            withContext(causal) {
                try {
                    proceed()
                } catch (failure: Throwable) {
                    capturedFailure = failure
                    null
                }
            }
        } catch (failure: Throwable) {
            record(invocation, start, failure, correlationId = causal.traceId)
            throw failure
        }
        val innerFailure = capturedFailure
        if (innerFailure != null) {
            record(invocation, start, innerFailure, correlationId = causal.traceId)
            throw innerFailure
        }
        record(invocation, start, null, result, causal.traceId)
        return result
    }

    private fun record(
        invocation: PortInvocation,
        startNanos: Long,
        failure: Throwable?,
        result: Any? = null,
        correlationId: String? = null,
    ) {
        val port = invocation.port
        val nodeId = (port.owner as? Unique)?.id?.toString()
        stream.emit { sequence, nanos ->
            AgentFact.Port(
                sequence = sequence,
                monotonicNanos = nanos,
                kind = if (failure == null) PortEventKind.Invoked else PortEventKind.Failed,
                portKey = port.key.key,
                portType = port.type.type,
                nodeId = nodeId,
                nodeLabel = (port.owner as? Unique)?.label?.takeIf(String::isNotBlank) ?: port.owner::class.simpleName,
                peerPortKey = invocation.edge?.id?.toString(),
                durationNanos = nanos - startNanos,
                failure = failure?.let { (it::class.simpleName + (it.message?.let { m -> ": " + m } ?: "")).redacted() },
                value = if (failure == null && watches?.watching(nodeId, port.key.key) == true) watchedValue(result) else null,
                cancelled = failure is CancellationException,
                correlationId = correlationId,
            )
        }
    }
}

/**
 * Watches ports appearing and being wired together.
 *
 * Structure and traffic are different questions, so lifecycle is a separate listener from the
 * interceptor: a graph can change shape without a single call crossing it. A function rather than
 * a class because `PortEventListener` is a function type, and JavaScript forbids implementing one.
 */
fun graphStructureTap(stream: FactStream): PortEventListener = { event ->
    stream.emit { sequence, nanos ->
        AgentFact.Port(
            sequence = sequence,
            monotonicNanos = nanos,
            kind = when (event) {
                is PortEvent.Created -> PortEventKind.Created
                is PortEvent.Connected -> PortEventKind.Connected
                is PortEvent.Disconnected -> PortEventKind.Disconnected
            },
            portKey = event.port.key.key,
            portType = event.port.type.type,
            peerPortKey = when (event) {
                is PortEvent.Connected -> event.other.key.key
                is PortEvent.Disconnected -> event.other.key.key
                else -> null
            },
        )
    }
}

/** Installs both taps and hands back the undo, so detaching leaves the graph as it was found. */
fun installGraphTaps(
    owner: PortCapability,
    ports: List<Attachable>,
    stream: FactStream,
    watches: PortWatches? = null,
): () -> Unit {
    val interceptor = GraphTap(stream, watches)
    val attached = atomic(ports.toSet())
    ports.forEach { it.addInterceptor(interceptor) }
    val structureTap = graphStructureTap(stream)
    val listener: PortEventListener = { event ->
        if (event is PortEvent.Created) {
            val target = event.port as? Attachable
            if (target != null) {
                var newlyAdded = false
                attached.update { current ->
                    if (target in current) {
                        newlyAdded = false
                        current
                    } else {
                        newlyAdded = true
                        current + target
                    }
                }
                if (newlyAdded) target.addInterceptor(interceptor)
            }
        }
        structureTap(event)
    }
    owner.addPortEventListener(listener)
    return {
        owner.removePortEventListener(listener)
        attached.getAndSet(emptySet()).forEach { it.removeInterceptor(interceptor) }
    }
}
