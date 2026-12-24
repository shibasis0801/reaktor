@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.shibasis.reaktor.service.contract

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.TraceContext
import dev.shibasis.reaktor.service.contract.stream.collecting
import dev.shibasis.reaktor.service.contract.stream.scoped
import dev.shibasis.reaktor.service.contract.stream.withinDeadline
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

abstract class Link(val deadline: Duration = DefaultDeadline) {
    val interceptors: Interceptors = Interceptors()

    var scope: InterceptorSource = InterceptorSource.None
        set(value) {
            field = value
            cachedChain.value = CompiledChain.Empty
        }

    var identity: () -> Map<String, Any?> = DefaultIdentity
        set(value) {
            field = value
            hasCustomIdentity = value !== DefaultIdentity
        }

    private var hasCustomIdentity: Boolean = false
    private val cachedChain = atomic(CompiledChain.Empty)

    abstract val transport: String

    open val endpoint: String? get() = null

    open val served: Served<*>? get() = null

    /**
     * When true, eligible calls without interceptors or ambient metadata use Rung F1
     * ([transmitFast]) bypassing Exchange/Metadata/Clock allocation.
     */
    open val supportsFastPath: Boolean get() = false

    fun intercept(vararg interceptor: Interceptor): Link = apply { interceptors.add(*interceptor) }

    internal fun compiledChain(): CompiledChain {
        val src = scope
        val pVer = Interceptors.processVersion
        val lVer = interceptors.version
        if (src is VersionedInterceptorSource) {
            val sVer = src.version
            val cur = cachedChain.value
            if (cur.matches(pVer, sVer, lVer)) return cur
            val list = buildOrdered(src)
            val next = CompiledChain(pVer, sVer, lVer, list)
            cachedChain.value = next
            return next
        }
        return CompiledChain(-1L, -1L, -1L, buildOrdered(src))
    }

    private fun buildOrdered(src: InterceptorSource): List<Installed> {
        val p = Interceptors.process.all
        val s = src.interceptors()
        val l = interceptors.all
        if (p.isEmpty() && s.isEmpty() && l.isEmpty()) return emptyList()
        return Interceptors.ordered(Interceptors.process.at(0), s, interceptors.at(0))
    }

    fun chain(): List<Installed> = compiledChain().installed

    protected fun canFastDispatch(operation: Call<*, *>): Boolean =
        compiledChain().isEmpty &&
            !hasCustomIdentity &&
            !CallAttributes.hasAmbient() &&
            operation.deadline == null && !operation.service.access.declared &&
            operation.idempotency != Idempotency.Keyed

    /**
     * Eligibility check for synchronous Rung F0 execution (`callSync` / `directHandle`),
     * where no CoroutineContext or Exchange exists to observe node-identity telemetry attributes
     * unless an interceptor is actually installed in the chain.
     */
    protected fun canFastDispatchSync(operation: Call<*, *>): Boolean =
        compiledChain().isEmpty && !hasCustomIdentity &&
            !CallAttributes.hasAmbient() &&
            operation.deadline == null && !operation.service.access.declared &&
            operation.idempotency != Idempotency.Keyed

    @Suppress("UNCHECKED_CAST")
    open suspend fun <In, Out> call(operation: Call<In, Out>, request: In): Out = try {
        if (supportsFastPath && canFastDispatch(operation) && canBypassContext()) {
            val answer = withTimeoutOrNull(deadline) { Answer(transmitFast(operation, request)) }
            if (answer == null) throw OutcomeUnknown("Deadline exceeded for ${operation.id}")
            answer.value
        } else {
            exchange(operation, request)
        }
    } catch (failure: CallFailure) {
        failure.answer as Out? ?: throw failure
    }

    private suspend fun canBypassContext(): Boolean {
        val ctx = currentCoroutineContext()
        return ctx[ServiceCall] == null &&
            ctx[ExchangeScope] == null &&
            ctx[CallAttributes] == null &&
            ctx[CallMetadata] == null && ctx[ScopedInterceptors] == null
    }

    /**
     * Rung F0 synchronous zero-allocation entry point for Tier-1 in-process links.
     */
    open fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out =
        throw UnsupportedOperationException("$transport links do not support synchronous F0 callSync for ${operation.id}")

    /**
     * Compiles a Rung F0 [DirectCallHandle] if this link supports zero-allocation synchronous dispatch.
     */
    open fun <In, Out> directHandle(operation: Call<In, Out>): DirectCallHandle<In, Out>? = null

    /**
     * Rung F1 fast suspending transport path (bypasses Exchange/Metadata/Clock when no interceptors apply).
     */
    protected open suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        exchange(operation, request)

    private suspend fun <In, Out> exchange(operation: Call<In, Out>, request: In): Out {
        val queued = TimeSource.Monotonic.markNow()
        val exchange = outgoing<In, Out>(Family.Call, operation, null, request, operation.deadline)
        return withContext(exchange.call + ExchangeScope(exchange)) {
            compiledChain().installed.proceed(exchange) { current ->
                val remaining = current.remaining
                val queueTime = queued.elapsedNow()
                if (remaining == Duration.ZERO) {
                    missedDeadline(current, queueTime, Duration.ZERO)
                    val subject = current.subject
                    throw Unavailable("The deadline for $subject passed before it was sent", 504, notExecuted = true)
                }
                if (remaining == null) return@proceed transmit(operation, current)
                current.metadata[Metadata.Deadline] = remaining.inWholeMilliseconds.coerceAtLeast(1).toString()
                val running = TimeSource.Monotonic.markNow()
                val answer = withTimeoutOrNull(remaining) { Answer(transmit(operation, current)) }
                if (answer != null) return@proceed answer.value
                missedDeadline(current, queueTime, running.elapsedNow())
                throw OutcomeUnknown("No answer for ${current.subject} within the deadline", cause = Unanswered(remaining))
            }
        }
    }

    private fun missedDeadline(exchange: Exchange<*, *>, queueTime: Duration, runTime: Duration) {
        Logger.w { "Service deadline missed operation=${exchange.subject} attempt=${exchange.attempt} queue_ms=${queueTime.inWholeMilliseconds} run_ms=${runTime.inWholeMilliseconds}" }
    }

    open fun <In, Out> stream(operation: Stream<In, Out>, request: In): Flow<Out> = flow {
        val exchange = outgoing<In, Flow<Out>>(Family.Stream, operation, null, request, null)
        emitAll(exchange.collecting {
            chain().proceed(exchange) { current -> current.withinDeadline { open(operation, current) } }
        })
    }

    /**
     * The transport leg of a client stream. Callers go through the operation, which runs this
     * link's interceptor chain first and then [sendClientStream]; links override this or that.
     */
    open suspend fun <In, Out> clientStream(operation: ClientStream<In, Out>, requests: Flow<In>): Out =
        throw UnsupportedOperationException("$transport links cannot run client streams such as ${operation.id}")

    /** The transport leg of a bidirectional stream; see [clientStream]. */
    open fun <In, Out> bidiStream(operation: BidiStream<In, Out>, requests: Flow<In>): Flow<Out> =
        throw UnsupportedOperationException("$transport links cannot run bidirectional streams such as ${operation.id}")

    /** Runs a client stream through this link's whole interceptor chain, then [sendClientStream]. */
    internal suspend fun <In, Out> exchangeClientStream(operation: ClientStream<In, Out>, requests: Flow<In>): Out {
        val exchange = outgoing<Flow<In>, Out>(Family.ClientStream, operation.carrying(), null, requests, null)
        return exchange.scoped {
            chain().proceed(exchange) { current -> current.withinDeadline { sendClientStream(operation, current) } }
        }
    }

    /** Runs a bidirectional stream through this link's whole interceptor chain, then [openBidiStream]. */
    internal fun <In, Out> exchangeBidiStream(operation: BidiStream<In, Out>, requests: Flow<In>): Flow<Out> = flow {
        val exchange = outgoing<Flow<In>, Flow<Out>>(Family.BidiStream, operation.carrying(), null, requests, null)
        emitAll(exchange.collecting {
            chain().proceed(exchange) { current -> current.withinDeadline { openBidiStream(operation, current) } }
        })
    }

    /** Sends a client stream once the chain admitted it. Defaults to [clientStream], which older links override. */
    protected open suspend fun <In, Out> sendClientStream(
        operation: ClientStream<In, Out>,
        exchange: Exchange<Flow<In>, Out>,
    ): Out = clientStream(operation, exchange.request)

    /** Opens a bidirectional stream once the chain admitted it. Defaults to [bidiStream]. */
    protected open fun <In, Out> openBidiStream(
        operation: BidiStream<In, Out>,
        exchange: Exchange<Flow<In>, Flow<Out>>,
    ): Flow<Out> = bidiStream(operation, exchange.request)

    suspend fun <M> publish(channel: Channel<M>, message: M) {
        val exchange = outgoing<M, Unit>(Family.Publish, null, channel, message, null)
        withContext(exchange.call + ExchangeScope(exchange)) {
            chain().proceed(exchange) { current ->
                current.remaining?.let { current.metadata[Metadata.Deadline] = it.inWholeMilliseconds.toString() }
                deliver(channel, current)
            }
        }
    }

    protected abstract suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out

    protected open fun <In, Out> open(operation: Stream<In, Out>, exchange: Exchange<In, Flow<Out>>): Flow<Out> =
        throw UnsupportedOperationException("$transport links cannot open streams such as ${operation.id}")

    protected open suspend fun <M> deliver(channel: Channel<M>, exchange: Exchange<M, Unit>): Unit =
        throw UnsupportedOperationException("$transport links cannot publish to ${channel.id}")

    private suspend fun <In, R> outgoing(
        family: Family,
        operation: Operation<In, *>?,
        channel: Channel<In>?,
        request: In,
        own: Duration?,
    ): Exchange<In, R> {
        val context = currentCoroutineContext()
        val caller = context[ServiceCall]
        val inherited = context[ExchangeScope]?.exchange?.deadline
        val attributes = CallAttributes.ambient() + caller?.attributes.orEmpty() + context[CallAttributes]?.values.orEmpty() + identity()
        val call = ServiceCall(caller?.trace?.child() ?: TraceContext.root(), caller?.trace?.spanId, attributes)
        val limit = own?.let { minOf(it, deadline) } ?: deadline
        val end = listOfNotNull(inherited, Clock.System.now() + limit).min()
        val service = operation?.service
        val metadata = Metadata().apply {
            (attributes[ServiceCall.SessionAttribute] as? String)?.takeIf { SessionValue.matches(it) }?.let { this[Metadata.Baggage] = "reaktor-session=$it" }
            this[Metadata.Environment] = (request as? Request)?.environment?.name ?: Request.defaultEnvironment.name
            service?.let { this[Metadata.Contract] = "${it.id}@${it.fingerprint}" }
            if (operation?.idempotency == Idempotency.Keyed) this[Metadata.IdempotencyKey] = Uuid.random().toString()
            (request as? Request)?.headers?.forEach { (name, value) -> this[name] = value }
            context[CallMetadata]?.values?.forEach { (name, value) -> this[name] = value }
            this[Metadata.Traceparent] = call.trace.traceparent
        }
        return Exchange(
            family = family,
            side = Side.Client,
            contract = service?.id ?: channel?.id.orEmpty(),
            name = operation?.name ?: "publish",
            operation = operation,
            channel = channel,
            request = request,
            metadata = metadata,
            attributes = (attributes + (TransportAttribute to transport)).toMutableMap(),
            call = call,
            deadline = end,
        )
    }

    companion object {
        const val TransportAttribute: String = "reaktor.transport"
        val DefaultDeadline: Duration = 25.seconds
        internal val SessionValue = Regex("[A-Za-z0-9_-]{1,96}")
        internal val DefaultIdentity: () -> Map<String, Any?> = { emptyMap() }
    }
}

private class Answer<T>(val value: T)

@Suppress("UNCHECKED_CAST")
private fun <In> Operation<*, *>.carrying(): Operation<In, *> = this as Operation<In, *>

class Unanswered(val within: Duration) : RuntimeException("No answer within $within")

class CallAttributes(val values: Map<String, Any?>) : AbstractCoroutineContextElement(CallAttributes) {
    companion object Key : CoroutineContext.Key<CallAttributes> {
        private val sources = atomic(emptyList<() -> Map<String, Any?>>())

        fun install(source: () -> Map<String, Any?>): () -> Unit {
            sources.update { it + source }
            return { sources.update { current -> current.filterNot { it === source } } }
        }

        internal fun hasAmbient(): Boolean = sources.value.isNotEmpty()

        internal fun ambient(): Map<String, Any?> {
            val current = sources.value
            if (current.isEmpty()) return emptyMap()
            return current.fold(emptyMap()) { all, source -> all + source() }
        }
    }
}

class CallMetadata(val values: Map<String, String>) : AbstractCoroutineContextElement(CallMetadata) {
    companion object Key : CoroutineContext.Key<CallMetadata>
}

internal suspend fun directMetadata(operation: Call<*, *>, request: Any?): Metadata {
    val metadata = Metadata((request as? Request)?.headers.orEmpty())
    currentCoroutineContext()[CallMetadata]?.values?.forEach { (name, value) -> metadata[name] = value }
    if (operation.idempotency == Idempotency.Keyed && Metadata.IdempotencyKey !in metadata) {
        metadata[Metadata.IdempotencyKey] = Uuid.random().toString()
    }
    return metadata
}
