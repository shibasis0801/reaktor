package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.service.HttpMethod
import dev.shibasis.reaktor.service.Response
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.TraceContext
import dev.shibasis.reaktor.service.contract.stream.authorize
import dev.shibasis.reaktor.service.contract.stream.bound
import dev.shibasis.reaktor.service.contract.stream.collecting
import dev.shibasis.reaktor.service.contract.stream.scoped
import dev.shibasis.reaktor.service.contract.stream.withinDeadline
import dev.shibasis.reaktor.service.idempotency.Deduplicating
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Wrapping the same implementation again must not reset its access rules or idempotency history. */
internal class ServerEndpoint {
    val interceptors: Interceptors = Interceptors()

    var scope: InterceptorSource = InterceptorSource.None
        set(value) {
            field = value
            cachedChain.value = CompiledChain.Empty
        }

    var identity: () -> Map<String, Any?> = Link.DefaultIdentity

    private val cachedChain = atomic(CompiledChain.Empty)
    var chain: CompiledChain
        get() = cachedChain.value
        set(value) { cachedChain.value = value }

    val idempotency by lazy { Deduplicating() }
}

class Served<S : Service>(val service: S) {
    private val endpoint = service.endpoint
    val interceptors get() = endpoint.interceptors
    var scope: InterceptorSource
        get() = endpoint.scope
        set(value) { endpoint.scope = value }
    var identity: () -> Map<String, Any?>
        get() = endpoint.identity
        set(value) { endpoint.identity = value }

    private fun fast(operation: Call<*, *>) =
        compiledChain().isEmpty && !service.access.declared && identity === Link.DefaultIdentity &&
            operation.idempotency != Idempotency.Keyed && operation.deadline == null && !CallAttributes.hasAmbient()

    private fun requireFast(operation: Call<*, *>) {
        if (!fast(operation)) {
            throw UnsupportedOperationException("Synchronous dispatch is unavailable for ${operation.id}")
        }
    }

    fun intercept(vararg interceptor: Interceptor): Served<S> = apply { interceptors.add(*interceptor) }

    internal fun compiledChain(): CompiledChain {
        val src = scope
        val pVer = Interceptors.processVersion
        val lVer = interceptors.version
        if (src is VersionedInterceptorSource) {
            val sVer = src.version
            val cur = endpoint.chain
            if (cur.matches(pVer, sVer, lVer)) return cur
            val list = buildOrdered(src)
            val next = CompiledChain(pVer, sVer, lVer, list)
            endpoint.chain = next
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

    val calls: List<Call<*, *>> get() = service.operations.filterIsInstance<Call<*, *>>()

    val streams: List<Stream<*, *>> get() = service.operations.filterIsInstance<Stream<*, *>>()

    /**
     * Rung F0 synchronous zero-allocation dispatch directly onto a [Service.handleSync] operation.
     */
    fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out {
        val own = answering(operation)
        requireFast(own)
        val sync = own.syncHandler
            ?: throw UnsupportedOperationException("${own.id} was not registered with handleSync")
        return sync(request)
    }

    /**
     * Rung F1 fast suspending dispatch skipping Exchange/Metadata when no server interceptors are active
     * and the handler opted in via [Service.handleFast] or [Service.handleSync].
     */
    suspend fun <In, Out> callFast(operation: Call<In, Out>, request: In): Out {
        return call(operation, request)
    }

    fun <In, Out> directHandle(operation: Call<In, Out>): DirectCallHandle<In, Out>? {
        val own = answering(operation)
        val sync = own.syncHandler ?: return null
        if (!fast(own)) return null
        val reqCodec = own.requestBinary
        val respCodec = own.responseBinary
        val rawFn: ((ByteArray, Int, Int, ByteArray, Int) -> Int)? =
            if (reqCodec != null && respCodec != null) {
                { req, reqOff, reqLen, respDst, respOff ->
                    val decoded = reqCodec.decode(req, reqOff, reqLen)
                    val result = sync(decoded)
                    respCodec.encodeInto(result, respDst, respOff)
                }
            } else null
        return DirectCallHandle(own.opId, own.slotIndex, sync, rawFn).guarded { requireFast(own) }
    }

    suspend fun <In, Out> call(
        operation: Call<In, Out>,
        request: In,
        metadata: Metadata = Metadata(),
        attributes: Map<String, Any?> = emptyMap(),
    ): Out {
        val own = answering(operation)
        val compiled = compiledChain()
        val context = currentCoroutineContext()
        if (own.isFastHandler && fast(own) && metadata.isEmpty() && attributes.isEmpty() &&
            context[ServiceCall] == null && context[CallMetadata] == null && context[ScopedInterceptors] == null &&
            context[CallAttributes] == null && context[ExchangeScope] == null
        ) return own.respond(request)
        val exchange = incoming<In, Out>(Family.Call, own, request, metadata, attributes)
        var running = false
        try {
            return exchange.scoped {
                compiled.installed.proceed(exchange) { current ->
                    current.authorize()
                    val run: Next<In, Out> = { accepted ->
                        accepted.withinDeadline {
                            running = true
                            own.respond(accepted.request)
                        }
                    }
                    if (own.idempotency == Idempotency.Keyed && !current.deduplicated) {
                        endpoint.idempotency.intercept(current, run)
                    } else run(current)
                }
            }
        } catch (refused: Unavailable) {
            throw if (running) refused else refused.beforeRunning()
        }
    }

    fun <In, Out> stream(
        operation: Stream<In, Out>,
        request: In,
        metadata: Metadata = Metadata(),
        attributes: Map<String, Any?> = emptyMap(),
    ): Flow<Out> = flow {
        val own = answering(operation)
        val exchange = incoming<In, Flow<Out>>(Family.Stream, own, request, metadata, attributes)
        emitAll(exchange.collecting {
            chain().proceed(exchange) { current ->
                current.authorize()
                current.bound(own.open(current.request))
            }
        })
    }

    /**
     * Serves a client stream through [incoming] and the whole interceptor chain, like a call: the
     * exchange's request is the stream of elements, so authentication, deadlines and telemetry see
     * it before the handler does.
     */
    suspend fun <In, Out> clientStream(
        operation: ClientStream<In, Out>,
        requests: Flow<In>,
        metadata: Metadata = Metadata(),
        attributes: Map<String, Any?> = emptyMap(),
    ): Out {
        val own = answering(operation)
        val exchange = incoming<Flow<In>, Out>(Family.ClientStream, own.carrying(), requests, metadata, attributes)
        return exchange.scoped {
            chain().proceed(exchange) { current ->
                current.authorize()
                current.withinDeadline { own.respond(current.request) }
            }
        }
    }

    /** Serves a bidirectional stream through [incoming] and the whole interceptor chain, like a stream. */
    fun <In, Out> bidiStream(
        operation: BidiStream<In, Out>,
        requests: Flow<In>,
        metadata: Metadata = Metadata(),
        attributes: Map<String, Any?> = emptyMap(),
    ): Flow<Out> = flow {
        val own = answering(operation)
        val exchange = incoming<Flow<In>, Flow<Out>>(Family.BidiStream, own.carrying(), requests, metadata, attributes)
        emitAll(exchange.collecting {
            chain().proceed(exchange) { current ->
                current.authorize()
                current.bound(own.respond(current.request))
            }
        })
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun handle(operation: Operation<*, *>, inbound: Inbound): Outbound {
        val call = operation as? Call<Any?, Any?>
            ?: return failure(405, "${operation.id} is a ${operation.family.name.lowercase()}, not a call")
        val request = try {
            call.binding.decode(call.request, inbound)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unreadable: Throwable) {
            return call.answer(unreadable.decodeFailure(call.id))
        }
        return try {
            val response = call(call, request, Metadata(inbound.headers), inbound.attributes)
            Outbound(statusOf(response, call.status), headersOf(response), service.wire.encode(call.response, response))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            call.answer(failure.reply(call.id, service.failureDisclosure)).noting(failure)
        }
    }

    /** Tells the client a refusal came before the operation ran, so even a non-retriable call may be retried. */
    private fun Outbound.noting(failure: Throwable): Outbound {
        if (failure !is Unavailable || !failure.notExecuted) return this
        return Outbound(status, headers + (Metadata.NOT_EXECUTED to "1"), body)
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun open(operation: Operation<*, *>, inbound: Inbound): Opened {
        val stream = operation as? Stream<Any?, Any?>
            ?: return Opened.Refused(failure(405, "${operation.id} is a ${operation.family.name.lowercase()}, not a stream"))
        val request = try {
            stream.binding.decode(stream.request, inbound)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unreadable: Throwable) {
            return Opened.Refused(stream.answer(unreadable.decodeFailure(stream.id)))
        }
        return try {
            val own = answering(stream)
            val exchange = incoming<Any?, Flow<Any?>>(Family.Stream, own, request, Metadata(inbound.headers), inbound.attributes)
            val opened = exchange.scoped {
                chain().proceed(exchange) { current ->
                    current.authorize()
                    current.bound(own.open(current.request))
                }
            }
            val unused = atomic(true)
            Opened.Streaming(exchange.collecting {
                check(unused.compareAndSet(true, false)) { "A wire stream can only be consumed once" }
                opened.map { element -> service.wire.encode(stream.response, element) }
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Opened.Refused(stream.answer(failure.reply(stream.id, service.failureDisclosure)))
        }
    }

    private fun Throwable.decodeFailure(subject: String): Reply {
        val disclosed = service.failureDisclosure == FailureDisclosure.Everything
        val detail = if (disclosed) ": ${message ?: "malformed"}" else ""
        return Reply.of(400, "The request for $subject did not parse$detail")
    }

    private fun Operation<*, *>.answer(reply: Reply): Outbound = service.wire.reply(reply, response.descriptor).let { worded ->
        Outbound(worded.status, worded.headers() + (ContentType to Json), json.encodeToString(JsonElement.serializer(), worded.body))
    }

    suspend fun handle(name: String, inbound: Inbound): Outbound =
        service.operation(name)?.let { handle(it, inbound) } ?: failure(404, "${service.id} has no operation '$name'")

    fun find(method: HttpMethod, path: String): Pair<Call<*, *>, Map<String, String>>? =
        calls.firstNotNullOfOrNull { call -> call.binding.match(method, path)?.let { call to it } }

    suspend fun dispatch(method: HttpMethod, path: String, inbound: Inbound): Outbound {
        val (call, parameters) = find(method, path) ?: return failure(404, "${service.id} has no route for $method $path")
        return handle(call, Inbound(inbound.pathParams + parameters, inbound.query, inbound.headers, inbound.body, inbound.attributes))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <O : Operation<*, *>> answering(operation: O): O {
        val slot = operation.slotIndex
        if (slot >= 0) {
            val bySlot = service.operationBySlot(slot)
            if (bySlot != null && bySlot.name == operation.name && bySlot.family == operation.family) {
                return bySlot as O
            }
        }
        return service.operation(operation.name)?.takeIf { it.family == operation.family } as? O
            ?: throw Rejected(404, "${service.id} does not answer ${operation.family.name.lowercase()} '${operation.name}'")
    }

    private suspend fun <In, R> incoming(
        family: Family,
        operation: Operation<In, *>,
        request: In,
        metadata: Metadata,
        attributes: Map<String, Any?>,
    ): Exchange<In, R> {
        val context = currentCoroutineContext()
        val local = context[ServiceCall]
        if (metadata.isEmpty() && context[ExchangeScope] == null) {
            context[CallMetadata]?.values?.forEach { (name, value) -> metadata[name] = value }
        }
        val parent = TraceContext.parse(metadata[Metadata.Traceparent]) ?: local?.trace
        val session = ServiceCall.sessionFromBaggage(metadata[Metadata.Baggage])
        val trusted = attributes + identity()
        val inherited = local?.attributes.orEmpty() + context[CallAttributes]?.values.orEmpty()
        val baggage = session?.let { mapOf(ServiceCall.SessionAttribute to it) }.orEmpty()
        val all = (CallAttributes.ambient() + inherited + baggage + trusted) - ServiceCall.AccessAttribute
        val call = ServiceCall(parent?.child() ?: TraceContext.root(), parent?.spanId, all)
        // A request can be retained and mutated by a local caller. Only a server interceptor
        // may add an access decision to this exchange, even while authentication suspends.
        val serverAttributes = all.toMutableMap()
        serverAttributes[ServiceCall.Attribute] = call
        val now = Clock.System.now()
        val header = metadata[Metadata.Deadline]?.let {
            it.toLongOrNull()?.milliseconds ?: throw Rejected(400, "Invalid deadline")
        }
        val limits = listOfNotNull(
            context[ExchangeScope]?.exchange?.deadline,
            header?.let { now + it },
            (operation as? Call<*, *>)?.deadline?.let { now + it },
        )
        return Exchange<In, R>(
            family = family,
            side = Side.Server,
            contract = service.id,
            name = operation.name,
            operation = operation,
            channel = null,
            request = request,
            metadata = metadata,
            attributes = serverAttributes,
            call = call,
            deadline = limits.minOrNull(),
        ).also {
            it.trustedSession = trusted[ServiceCall.SessionAttribute] as? String
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <In> Operation<*, *>.carrying(): Operation<In, *> = this as Operation<In, *>

    companion object {
        const val ContentType = "content-type"
        const val Json = "application/json"

        fun failure(status: Int, message: String, problem: JsonElement? = null): Outbound =
            Outbound(status, mapOf(ContentType to Json), json.encodeToString(JsonElement.serializer(), Reply.of(status, message, problem).body))

        private fun headersOf(response: Any?): Map<String, String> {
            val carried = (response as? Response)?.transportHeaders.orEmpty()
            return if (carried.keys.any { it.equals(ContentType, ignoreCase = true) }) carried else carried + (ContentType to Json)
        }

        private fun Reply.headers(): Map<String, String> =
            retryAfter?.let { mapOf(Metadata.RetryAfter to it.inWholeSeconds.coerceAtLeast(1).toString()) }.orEmpty()
    }
}

class LocalLink(
    override val served: Served<*>,
    deadline: Duration = DefaultDeadline,
    private val fastPath: Boolean = false,
) : Link(deadline) {
    constructor(service: Service, deadline: Duration = DefaultDeadline, fastPath: Boolean = false) :
        this(Served(service), deadline, fastPath)

    override val transport: String get() = "local"

    override val supportsFastPath: Boolean
        get() = fastPath && served.compiledChain().isEmpty &&
            served.identity === Link.DefaultIdentity && !served.service.access.declared

    override fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out {
        if (!canFastDispatchSync(operation)) {
            throw UnsupportedOperationException("Cannot invoke callSync on ${operation.id} with active interceptors or ambient attributes")
        }
        return served.callSync(operation, request)
    }

    override fun <In, Out> directHandle(operation: Call<In, Out>): DirectCallHandle<In, Out>? =
        if (canFastDispatchSync(operation)) served.directHandle(operation)?.guarded {
            if (!canFastDispatchSync(operation)) throw UnsupportedOperationException("Direct dispatch disabled")
        } else null

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out {
        val own = served.service.operationBySlot(operation.slotIndex) as? Call<*, *>
            ?: served.service.operation(operation.name) as? Call<*, *>
        return if (supportsFastPath && own?.isFastHandler == true &&
            own.deadline == null && own.idempotency != Idempotency.Keyed
        ) {
            served.callFast(operation, request)
        } else {
            super.transmitFast(operation, request)
        }
    }

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        served.call(operation, exchange.request, exchange.metadata.copy(), forwarded(exchange))

    override fun <In, Out> open(operation: Stream<In, Out>, exchange: Exchange<In, Flow<Out>>): Flow<Out> =
        served.stream(operation, exchange.request, exchange.metadata.copy(), forwarded(exchange))

    override suspend fun <In, Out> clientStream(operation: ClientStream<In, Out>, requests: Flow<In>): Out =
        exchangeClientStream(operation, requests)

    override fun <In, Out> bidiStream(operation: BidiStream<In, Out>, requests: Flow<In>): Flow<Out> =
        exchangeBidiStream(operation, requests)

    override suspend fun <In, Out> sendClientStream(
        operation: ClientStream<In, Out>,
        exchange: Exchange<Flow<In>, Out>,
    ): Out = served.clientStream(operation, exchange.request, exchange.metadata.copy(), forwarded(exchange))

    override fun <In, Out> openBidiStream(
        operation: BidiStream<In, Out>,
        exchange: Exchange<Flow<In>, Flow<Out>>,
    ): Flow<Out> = served.bidiStream(operation, exchange.request, exchange.metadata.copy(), forwarded(exchange))

    private fun forwarded(exchange: Exchange<*, *>): Map<String, Any?> =
        exchange.attributes.filterKeys { it.startsWith(Forwarded) }

    companion object {
        const val Forwarded = "forward."
    }
}
