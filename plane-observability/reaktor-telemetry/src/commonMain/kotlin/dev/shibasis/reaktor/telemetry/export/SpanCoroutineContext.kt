package dev.shibasis.reaktor.telemetry.export

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Scope
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.StatusData
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement

@OptIn(ExperimentalApi::class)
internal class PortSpan(
    private val span: Span,
    attributes: Map<String, String>,
    status: StatusData = StatusData.Unset,
) : Span by span {
    private val strings = atomic(attributes)
    private val outcome = atomic(status)

    val attributes: Map<String, String> get() = strings.value

    override fun setStringAttribute(key: String, value: String) {
        span.setStringAttribute(key, value)
        strings.update { it + (key to value) }
    }

    override fun setStatus(status: StatusData) {
        outcome.value = status
    }

    override fun end() {
        span.setStatus(outcome.value)
        span.end()
    }

    override fun end(timestamp: Long) {
        span.setStatus(outcome.value)
        span.end(timestamp)
    }
}

internal expect fun PortSpan.asCoroutineContext(): CoroutineContext

@OptIn(ExperimentalApi::class)
internal expect fun PortSpan.attachSpanScope(): Scope

internal expect fun currentPortSpan(): PortSpan?

internal class SpanCoroutineParent(val spanId: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SpanCoroutineParent>
}
