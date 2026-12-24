package dev.shibasis.reaktor.telemetry.export

import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.TraceContext
import dev.shibasis.reaktor.telemetry.port.ReaktorAttributes
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

@OptIn(ExperimentalApi::class)
class ClientOperations(
    private val telemetry: OpenTelemetry,
    private val attributes: () -> Map<String, String>,
    private val enabled: () -> Boolean = { true },
) {
    fun <T> trace(name: String, subject: Map<String, String> = emptyMap(), block: () -> T): T {
        if (!enabled()) return block()
        val operation = start(name, subject, captureClientOperation())
        val scope = operation.span.attachSpanScope()
        return try {
            block()
        } catch (failure: Throwable) {
            operation.fail(failure)
            throw failure
        } finally {
            try { operation.end() } finally { scope.detach() }
        }
    }

    suspend fun <T> traceAsync(name: String, subject: Map<String, String> = emptyMap(), block: suspend () -> T): T {
        if (!enabled()) return block()
        val parent = currentCoroutineContext()[ClientOperationContext] ?: captureClientOperation()
        val operation = start(name, subject, parent)
        return try {
            withContext(operation.context) { block() }
        } catch (failure: Throwable) {
            operation.fail(failure)
            throw failure
        } finally {
            operation.end()
        }
    }

    fun record(name: String, duration: Duration, subject: Map<String, String> = emptyMap(), parent: ClientOperationContext? = null,
               ended: Instant = Clock.System.now()) {
        if (!enabled() || duration.isNegative() || duration.isInfinite()) return
        start(name, subject, parent, ended - duration).end(duration, ended)
    }

    private fun start(name: String, subject: Map<String, String>, parent: ClientOperationContext?, at: Instant? = null): Operation {
        val values = parent?.attributes.orEmpty() + attributes() + subject
        val span = telemetry.tracerProvider.getTracer("reaktor.client.operations", "1.0.0").startSpan(
            name, spanKind = SpanKind.INTERNAL,
            parentContext = parent?.span?.let(rootContext()::storeSpan),
            startTimestamp = at?.epochNanos ?: 0,
        ) { values.forEach { (key, value) -> if (value.isNotEmpty()) setStringAttribute(key, value) } }
        return Operation(PortSpan(span, values.filterValues(String::isNotEmpty), StatusData.Ok), values)
    }

    private class Operation(val span: PortSpan, attributes: Map<String, String>) {
        private val started = TimeSource.Monotonic.markNow()
        val context = span.asCoroutineContext() + SpanCoroutineParent(span.spanContext.spanId) + ClientOperationContext(span) + ServiceCall(
            TraceContext(span.spanContext.traceId, span.spanContext.spanId, span.spanContext.traceFlags.isSampled),
            span.parent?.spanId, attributes,
        )

        fun fail(failure: Throwable) {
            if (failure is CancellationException) span.setBooleanAttribute(ReaktorAttributes.Cancelled, true)
            else span.setStatus(StatusData.Error(failure::class.simpleName ?: "Throwable"))
        }

        fun end(elapsed: Duration = started.elapsedNow(), at: Instant? = null) {
            span.setLongAttribute(ReaktorAttributes.DurationNanos, elapsed.inWholeNanoseconds)
            if (at == null) span.end() else span.end(at.epochNanos)
        }
    }
}

private val Instant.epochNanos: Long get() = epochSeconds * 1_000_000_000 + nanosecondsOfSecond

@OptIn(ExperimentalApi::class)
class ClientOperationContext internal constructor(private val active: PortSpan) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ClientOperationContext>
    val span: Span get() = active
    internal val attributes: Map<String, String> get() = active.attributes
    val context: CoroutineContext get() = this + active.asCoroutineContext() + SpanCoroutineParent(span.spanContext.spanId) + ServiceCall(
        TraceContext(span.spanContext.traceId, span.spanContext.spanId, span.spanContext.traceFlags.isSampled),
        span.parent.spanId, attributes,
    )
}

@OptIn(ExperimentalApi::class)
fun captureClientOperation(): ClientOperationContext? = currentPortSpan()?.takeIf { it.spanContext.isValid }?.let(::ClientOperationContext)
