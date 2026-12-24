package dev.shibasis.reaktor.telemetry.export

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/** Whether an exporter has a destination. *Not configured* is a state the pipeline reports, never a failure. */
sealed interface ExportReadiness {
    data object Ready : ExportReadiness

    data class NotConfigured(val reason: String) : ExportReadiness
}

/** An exporter that can tell, without sending anything, that it has no destination configured. */
interface ReadinessReporting {
    val readiness: ExportReadiness
}

/** Why the most recent export failed. Never the failure's message, which can carry an endpoint or a credential. */
sealed interface ExportFailure {
    data object Rejected : ExportFailure

    data class Threw(val type: String) : ExportFailure
}

/**
 * What the processor is doing to itself, for D18 self-monitoring. *No data* is a state.
 *
 * [unconfigured] counts spans the exporter could not send because it has no destination: they stay wherever the
 * exporter keeps them locally and are not failures. [failed] counts only spans a configured exporter rejected or
 * threw on, and [lastFailure] says which. [readiness] is the exporter's state at the time of the reading.
 */
data class SpanPipelineHealth(
    val accepted: Long,
    val exported: Long,
    val dropped: Long,
    val failed: Long,
    val queued: Int,
    val unconfigured: Long = 0,
    val readiness: ExportReadiness = ExportReadiness.Ready,
    val lastFailure: ExportFailure? = null,
) {
    val healthy: Boolean get() = dropped == 0L && failed == 0L
    val configured: Boolean get() = readiness is ExportReadiness.Ready
}

/**
 * D2 — the bounded batching processor.
 *
 * Four properties the design requires of anything that observes a running system:
 *
 * 1. **The producer never blocks.** `onEnd` only offers to a bounded channel. A full queue drops
 *    rather than suspending the traced call, because a tool that perturbs the timing of the thing
 *    it inspects cannot be used to debug timing.
 * 2. **Every drop is counted.** [health] reports drops, so a gap in the record is visible as a
 *    gap rather than as quiescence.
 * 3. **Batches are bounded.** At most [maxBatchSize] spans per export, so one burst cannot turn
 *    into one enormous request.
 * 4. **An exporter with no destination is not failing.** A batch refused while [readiness] says
 *    the exporter is not configured is counted as unconfigured, not failed, so an install without
 *    an OTLP endpoint reports that state instead of a stream of failures.
 */
@OptIn(ExperimentalApi::class)
class ReaktorSpanProcessor(
    private val exporter: SpanExporter,
    scope: CoroutineScope,
    private val maxBatchSize: Int = 50,
    maxQueuedSpans: Int = 2048,
    private val batchWindow: Duration = Duration.ZERO,
    readiness: () -> ExportReadiness = { (exporter as? ReadinessReporting)?.readiness ?: ExportReadiness.Ready },
) : SpanProcessor {

    init {
        require(maxBatchSize in 1..10_000) { "maxBatchSize must be between 1 and 10000" }
        require(maxQueuedSpans >= maxBatchSize) { "The queue must hold at least one batch" }
        require(batchWindow.isFinite() && !batchWindow.isNegative()) { "batchWindow must be finite and nonnegative" }
    }

    private sealed interface Entry {
        class Span(val data: SpanData) : Entry
        class Flush(val result: CompletableDeferred<OperationResultCode>) : Entry
    }

    private val accepted = atomic(0L)
    private val exported = atomic(0L)
    private val dropped = atomic(0L)
    private val failed = atomic(0L)
    private val unconfigured = atomic(0L)
    private val lastFailure = atomic<ExportFailure?>(null)
    private val probe = atomic(readiness)
    private val queued = atomic(0)
    private val stopped = atomic(false)
    private val queue = Channel<Entry>(capacity = maxQueuedSpans, onUndeliveredElement = { entry ->
        if (entry is Entry.Span) {
            queued.decrementAndGet()
            dropped.incrementAndGet()
        }
    })
    private val shutdownLock = Mutex()
    private var shutdownResult: OperationResultCode? = null

    private val worker = scope.async {
        var successful = true
        var next = queue.receiveCatching().getOrNull()
        while (next != null) {
            val pending = when (val entry = next) {
                is Entry.Span -> {
                    val batch = ArrayList<SpanData>(maxBatchSize)
                    addSpan(batch, entry)
                    val flush = try {
                        collect(batch)
                    } catch (cancelled: CancellationException) {
                        failed.addAndGet(batch.size.toLong())
                        throw cancelled
                    }
                    successful = exportBatch(batch) && successful
                    flush
                }
                is Entry.Flush -> {
                    val downstream = try {
                        exporter.forceFlush()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        OperationResultCode.Failure
                    }
                    entry.result.complete(resultCode(successful && downstream is OperationResultCode.Success))
                    successful = true
                    null
                }
            }
            next = pending ?: queue.receiveCatching().getOrNull()
        }
        successful
    }.also { it.invokeOnCompletion { queue.cancel() } }

    private fun addSpan(batch: MutableList<SpanData>, span: Entry.Span) {
        queued.decrementAndGet()
        batch += span.data
    }

    private suspend fun collect(batch: MutableList<SpanData>): Entry.Flush? {
        while (batch.size < maxBatchSize) {
            when (val entry = queue.tryReceive().getOrNull()) {
                is Entry.Span -> addSpan(batch, entry)
                is Entry.Flush -> return entry
                null -> break
            }
        }
        if (batch.size == maxBatchSize || !batchWindow.isPositive()) return null
        return coroutineScope {
            val deadline = async(start = CoroutineStart.UNDISPATCHED) { delay(batchWindow) }
            try {
                while (batch.size < maxBatchSize) {
                    val entry = select<Entry?> {
                        deadline.onAwait { null }
                        queue.onReceiveCatching { it.getOrNull() }
                    }
                    when (entry) {
                        is Entry.Span -> addSpan(batch, entry)
                        is Entry.Flush -> return@coroutineScope entry
                        null -> break
                    }
                }
                null
            } finally {
                deadline.cancel()
            }
        }
    }

    override fun isStartRequired(): Boolean = false

    override fun isEndRequired(): Boolean = true

    override fun onStart(span: ReadWriteSpan, parentContext: Context) = Unit

    override fun onEnding(span: ReadWriteSpan) = Unit

    override fun onEnd(span: ReadableSpan) {
        if (stopped.value) {
            dropped.incrementAndGet()
            return
        }
        accepted.incrementAndGet()
        val entry = Entry.Span(span.toSpanData())
        queued.incrementAndGet()
        if (queue.trySend(entry).isFailure) {
            queued.decrementAndGet()
            dropped.incrementAndGet()
        }
    }

    override suspend fun forceFlush(): OperationResultCode {
        val result = CompletableDeferred<OperationResultCode>()
        try {
            queue.send(Entry.Flush(result))
        } catch (_: ClosedSendChannelException) {
            return OperationResultCode.Failure
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            return OperationResultCode.Failure
        }
        return select {
            result.onAwait { it }
            worker.onJoin { OperationResultCode.Failure }
        }
    }

    override suspend fun shutdown(): OperationResultCode = shutdownLock.withLock {
        shutdownResult?.let { return@withLock it }
        stopped.value = true
        queue.close()
        val sent = try {
            worker.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        }
        val flushed = exporter.forceFlush()
        val closed = exporter.shutdown()
        resultCode(sent && flushed is OperationResultCode.Success && closed is OperationResultCode.Success)
            .also { shutdownResult = it }
    }

    val health: SpanPipelineHealth
        get() = SpanPipelineHealth(
            accepted = accepted.value,
            exported = exported.value,
            dropped = dropped.value,
            failed = failed.value,
            queued = queued.value,
            unconfigured = unconfigured.value,
            readiness = probe.value(),
            lastFailure = lastFailure.value,
        )

    /**
     * Where [ExportReadiness] comes from, for an owner that learns it only after the installation
     * built this processor, such as one whose transport is configured or signed in later.
     */
    fun readinessFrom(source: () -> ExportReadiness) {
        probe.value = source
    }

    /** Counts [batch] as exported, unconfigured or failed; only a configured exporter's refusal fails. */
    private suspend fun exportBatch(batch: List<SpanData>): Boolean {
        val spans = batch.size.toLong()
        val failure = attempt(batch)
        return when {
            failure == null -> {
                exported.addAndGet(spans)
                true
            }

            probe.value() is ExportReadiness.NotConfigured -> {
                unconfigured.addAndGet(spans)
                true
            }

            else -> {
                failed.addAndGet(spans)
                lastFailure.value = failure
                false
            }
        }
    }

    /** Exports [batch]: nothing when the exporter accepted it, otherwise why it did not. */
    private suspend fun attempt(batch: List<SpanData>): ExportFailure? = try {
        val result = exporter.export(batch)
        if (result is OperationResultCode.Success) null else ExportFailure.Rejected
    } catch (cancelled: CancellationException) {
        failed.addAndGet(batch.size.toLong())
        throw cancelled
    } catch (expectedFailure: Exception) {
        ExportFailure.Threw(expectedFailure::class.simpleName ?: "Exception")
    }

    private fun resultCode(successful: Boolean) =
        if (successful) OperationResultCode.Success else OperationResultCode.Failure
}
