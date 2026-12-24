package dev.shibasis.reaktor.portgraph.causal

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/**
 * Lightweight coroutine-propagated causal trace context linking:
 * UI Element -> Navigation Route -> Graph Node -> Port Invocation -> Service / HTTP / FFI Call -> Logs.
 *
 * Carried in `CoroutineContext` with zero thread-local hacks so it works identically across
 * Android, iOS, Desktop JVM, and JS/Wasm.
 */
data class CausalContext(
    val traceId: String = newTraceId(),
    val spanId: String = newSpanId(),
    val parentSpanId: String? = null,
    val rootActionId: String? = null,
    val originElementId: String? = null,
    val originRoute: String? = null,
    val originNodeId: String? = null,
    val originPortKey: String? = null,
) : AbstractCoroutineContextElement(Key) {

    /** Creates a child span preserving root attribution while updating the active node/port. */
    fun child(
        nodeId: String? = originNodeId,
        portKey: String? = originPortKey,
        elementId: String? = originElementId,
        route: String? = originRoute,
    ): CausalContext = copy(
        spanId = newSpanId(),
        parentSpanId = spanId,
        originNodeId = nodeId ?: originNodeId,
        originPortKey = portKey ?: originPortKey,
        originElementId = elementId ?: originElementId,
        originRoute = route ?: originRoute,
    )

    /** W3C Trace Context `traceparent` header value (`00-<32hex>-<16hex>-01`). */
    fun toTraceParent(): String = "00-${traceId.toHexLen(32)}-${spanId.toHexLen(16)}-01"

    companion object Key : CoroutineContext.Key<CausalContext> {
        fun newTraceId(): String = Uuid.random().toString().replace("-", "")
        fun newSpanId(): String = Uuid.random().toString().replace("-", "").take(16)
    }
}

private fun String.toHexLen(length: Int): String {
    val clean = filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.lowercase()
    return when {
        clean.length >= length -> clean.take(length)
        clean.isEmpty() -> "0".repeat(length)
        else -> clean.padStart(length, '0')
    }
}
