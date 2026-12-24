package dev.shibasis.reaktor.telemetry

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.SpanCreationAction
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.TraceFlags
import io.opentelemetry.kotlin.tracing.TraceState
import io.opentelemetry.kotlin.tracing.Tracer

/** Captures what the interceptor emitted, so assertions are about spans rather than about a mock. */
@OptIn(ExperimentalApi::class)
class RecordingTracer : Tracer {
    val spans = mutableListOf<RecordedSpan>()

    override fun enabled(): Boolean = true

    override fun startSpan(
        name: String,
        parentContext: Context?,
        spanKind: SpanKind,
        startTimestamp: Long,
        action: (SpanCreationAction.() -> Unit)?,
    ): Span = RecordedSpan(name, spanKind).also { span -> action?.invoke(span); spans += span }
}

@OptIn(ExperimentalApi::class)
class RecordedSpan(
    private var spanName: String,
    val spanKind: SpanKind,
) : Span, SpanCreationAction {
    private val attrs = mutableMapOf<String, Any>()
    private var recordedStatus: StatusData = StatusData.Unset
    var ended = false
        private set
    var endCount = 0
        private set

    val attributes: Map<String, Any> get() = attrs
    val name: String get() = spanName
    val status: StatusData get() = recordedStatus
    override val parent: SpanContext get() = StubSpanContext
    override val spanContext: SpanContext get() = StubSpanContext

    override fun setName(name: String) { spanName = name }
    override fun setStatus(status: StatusData) { recordedStatus = status }
    override fun end() { ended = true; endCount++ }
    override fun end(timestamp: Long) = end()
    override fun isRecording(): Boolean = !ended

    override fun setStringAttribute(key: String, value: String) { attrs[key] = value }
    override fun setBooleanAttribute(key: String, value: Boolean) { attrs[key] = value }
    override fun setLongAttribute(key: String, value: Long) { attrs[key] = value }
    override fun setDoubleAttribute(key: String, value: Double) { attrs[key] = value }
    override fun setStringListAttribute(key: String, value: List<String>) { attrs[key] = value }
    override fun setBooleanListAttribute(key: String, value: List<Boolean>) { attrs[key] = value }
    override fun setLongListAttribute(key: String, value: List<Long>) { attrs[key] = value }
    override fun setDoubleListAttribute(key: String, value: List<Double>) { attrs[key] = value }
    override fun setByteArrayAttribute(key: String, value: ByteArray) { attrs[key] = value }
    override fun setAnyValueAttribute(key: String, value: AnyValue) { attrs[key] = value }

    override fun addEvent(
        name: String,
        timestamp: Long,
        attributes: (AttributesMutator.() -> Unit)?,
    ) = Unit

    override fun addLink(
        spanContext: SpanContext,
        attributes: (AttributesMutator.() -> Unit)?,
    ) = Unit
}

@OptIn(ExperimentalApi::class)
object StubSpanContext : SpanContext {
    override val traceId: String get() = "0".repeat(32)
    override val traceIdBytes: ByteArray get() = ByteArray(16)
    override val spanId: String get() = "0".repeat(16)
    override val spanIdBytes: ByteArray get() = ByteArray(8)
    override val traceFlags: TraceFlags get() = error("not needed by these tests")
    override val traceState: TraceState get() = error("not needed by these tests")
    override val isValid: Boolean get() = false
    override val isRemote: Boolean get() = false
}
