package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.service.HttpMethod
import dev.shibasis.reaktor.service.kernel.McpVisibility
import dev.shibasis.reaktor.service.kernel.ServiceKernel
import io.ktor.http.decodeURLPart
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.KSerializer
import kotlin.time.Duration

enum class Family { Call, Stream, ClientStream, BidiStream, Publish, Deliver }

sealed class Operation<In, Out>(
    val service: Service,
    val name: String,
    val request: KSerializer<In>,
    val response: KSerializer<Out>,
    val route: Route?,
    val effect: Effect,
    val idempotency: Idempotency,
    val summary: String,
) {
    abstract val family: Family

    val id: String get() = "${service.id}/$name"

    /** Deterministic 32-bit FNV-1a operation id shared with native C++23 / polyglot FFI tables. */
    val opId: UInt = fnv1a32("${service.id}@${service.version}/$name")

    /** Dense 0-based declaration slot index assigned by [Service.declare] for O(1) array dispatch. */
    var slotIndex: Int = -1
        internal set

    val binding: Route get() = route ?: Route(HttpMethod.POST, "/${service.id}/$name")

    val retriable: Boolean get() = effect.retriable || idempotency != Idempotency.None

    override fun toString(): String = "$family($id)"

}

class Call<In, Out> @PublishedApi internal constructor(
    service: Service,
    name: String,
    request: KSerializer<In>,
    response: KSerializer<Out>,
    route: Route?,
    effect: Effect,
    idempotency: Idempotency,
    val deadline: Duration?,
    val status: Int,
    private val handler: (suspend (In) -> Out)?,
    summary: String = "",
    val requestBinary: BinaryCodec<In>? = null,
    val responseBinary: BinaryCodec<Out>? = null,
    internal val syncHandler: ((In) -> Out)? = null,
    val isFastHandler: Boolean = false,
) : Operation<In, Out>(service, name, request, response, route, effect, idempotency, summary) {
    override val family: Family get() = Family.Call

    val hasBinaryCodec: Boolean get() = requestBinary != null && responseBinary != null

    suspend operator fun invoke(request: In): Out {
        if (handler == null) return service.link.call(this, request)
        return service.direct.call(this, request, directMetadata(this, request))
    }

    internal suspend fun respond(request: In): Out {
        val own = handler
        return if (own != null) own(request) else service.link.call(this, request)
    }

    /**
     * Rung F0 non-suspending zero-allocation synchronous call path for admitted Tier-1 links
     * and [handleSync] operations.
     */
    fun callSync(request: In): Out {
        if (handler != null) return service.direct.callSync(this, request)
        return service.link.callSync(this, request)
    }

    internal fun answering(block: suspend (In) -> Out, fast: Boolean = false) =
        Call(service, name, request, response, route, effect, idempotency, deadline, status, block, summary, requestBinary, responseBinary, null, fast)
            .also { it.slotIndex = this.slotIndex }

    internal fun answeringSync(block: (In) -> Out) =
        Call(service, name, request, response, route, effect, idempotency, deadline, status, { block(it) }, summary, requestBinary, responseBinary, block, true)
            .also { it.slotIndex = this.slotIndex }
}

fun <Out> Call<Unit, Out>.callSync(): Out = callSync(Unit)

suspend operator fun <Out> Call<Unit, Out>.invoke(): Out = invoke(Unit)

class Stream<In, Out> @PublishedApi internal constructor(
    service: Service,
    name: String,
    request: KSerializer<In>,
    element: KSerializer<Out>,
    route: Route?,
    effect: Effect,
    private val handler: ((In) -> Flow<Out>)?,
    summary: String = "",
    private val opening: (suspend (In) -> Flow<Out>)? = null,
    val requestBinary: BinaryCodec<In>? = null,
    val responseBinary: BinaryCodec<Out>? = null,
    val deltaSync: Boolean = false,
) : Operation<In, Out>(service, name, request, element, route, effect, Idempotency.Natural, summary) {
    override val family: Family get() = Family.Stream

    val hasBinaryCodec: Boolean get() = requestBinary != null && responseBinary != null

    operator fun invoke(request: In): Flow<Out> = if (handler == null && opening == null) {
        service.link.stream(this, request)
    } else service.direct.stream(this, request)

    internal suspend fun open(request: In): Flow<Out> =
        opening?.invoke(request) ?: handler?.invoke(request) ?: service.link.stream(this, request)

    internal fun answering(block: (In) -> Flow<Out>) = Stream(service, name, request, response, route, effect, block, summary, null, requestBinary, responseBinary, deltaSync)
        .also { it.slotIndex = this.slotIndex }

    internal fun answeringOpening(block: suspend (In) -> Flow<Out>) =
        Stream(service, name, request, response, route, effect, null, summary, opening = block, requestBinary = requestBinary, responseBinary = responseBinary, deltaSync = deltaSync)
            .also { it.slotIndex = this.slotIndex }
}

operator fun <Out> Stream<Unit, Out>.invoke(): Flow<Out> = invoke(Unit)

class ClientStream<In, Out> @PublishedApi internal constructor(
    service: Service,
    name: String,
    element: KSerializer<In>,
    response: KSerializer<Out>,
    route: Route?,
    effect: Effect,
    private val handler: (suspend (Flow<In>) -> Out)?,
    summary: String = "",
    val requestBinary: BinaryCodec<In>? = null,
    val responseBinary: BinaryCodec<Out>? = null,
) : Operation<In, Out>(service, name, element, response, route, effect, Idempotency.None, summary) {
    override val family: Family get() = Family.ClientStream

    val hasBinaryCodec: Boolean get() = requestBinary != null && responseBinary != null

    suspend operator fun invoke(requests: Flow<In>): Out {
        if (handler == null) return service.link.exchangeClientStream(this, requests)
        return service.direct.clientStream(this, requests)
    }

    internal suspend fun respond(requests: Flow<In>): Out {
        val own = handler
        return if (own != null) own(requests) else service.link.exchangeClientStream(this, requests)
    }

    internal fun answering(block: suspend (Flow<In>) -> Out) =
        ClientStream(service, name, request, response, route, effect, block, summary, requestBinary, responseBinary)
            .also { it.slotIndex = this.slotIndex }
}

class BidiStream<In, Out> @PublishedApi internal constructor(
    service: Service,
    name: String,
    requestElement: KSerializer<In>,
    responseElement: KSerializer<Out>,
    route: Route?,
    effect: Effect,
    private val handler: ((Flow<In>) -> Flow<Out>)?,
    summary: String = "",
    val requestBinary: BinaryCodec<In>? = null,
    val responseBinary: BinaryCodec<Out>? = null,
) : Operation<In, Out>(service, name, requestElement, responseElement, route, effect, Idempotency.None, summary) {
    override val family: Family get() = Family.BidiStream

    val hasBinaryCodec: Boolean get() = requestBinary != null && responseBinary != null

    operator fun invoke(requests: Flow<In>): Flow<Out> {
        if (handler == null) return service.link.exchangeBidiStream(this, requests)
        return service.direct.bidiStream(this, requests)
    }

    internal fun respond(requests: Flow<In>): Flow<Out> =
        handler?.invoke(requests) ?: service.link.exchangeBidiStream(this, requests)

    internal fun answering(block: (Flow<In>) -> Flow<Out>) =
        BidiStream(service, name, request, response, route, effect, block, summary, requestBinary, responseBinary)
            .also { it.slotIndex = this.slotIndex }
}

data class Route(val method: HttpMethod, val path: String) {
    val parameters: List<String> get() = Parameter.findAll(path).map { it.groupValues[1] }.toList()

    private val pattern: Regex by lazy {
        Regex("^" + path.trimEnd('/').split(Parameter).joinToString("([^/]+)") { Regex.escape(it) } + "/?$")
    }

    fun match(method: HttpMethod, candidate: String): Map<String, String>? {
        if (method != this.method) return null
        val found = pattern.matchEntire(candidate.substringBefore('?')) ?: return null
        return parameters.zip(found.groupValues.drop(1).map { it.decodeURLPart() }).toMap()
    }

    private companion object {
        val Parameter = Regex("\\{([^}/]+)\\}")
    }
}

enum class Effect {
    ReadOnly,
    LocalEphemeral,
    LocalArtifactWrite,
    SourceWrite,
    DeviceWrite,
    LiveRead,
    NonProductionWrite,
    ProductionReversibleWrite,
    CredentialWrite,
    DataMigration,
    Destructive,
    UnknownRemoteEffect;

    val retriable: Boolean get() = this == ReadOnly || this == LiveRead
}

enum class Idempotency { None, Natural, Keyed }

/**
 * Whether and how an operation may be offered to agents as an MCP tool. Exposure is opt-in, so an
 * operation nobody marked stays [Hidden], and each level is checked against the operation's
 * [Effect] when it is declared.
 */
enum class McpExposure {
    /** Never listed as a tool. */
    Hidden,

    /** Listed and callable at will; only for operations whose effect is a read. */
    Read,

    /** Listed, but an agent must have a person confirm each call. Any effect may use it. */
    Confirm,

    /** Listed and callable directly; refused for production, credential, migration, destructive and unknown effects. */
    Act;

    /** True when an operation with [effect] may be exposed this way. */
    fun admits(effect: Effect): Boolean = visibility(effect) != McpVisibility.Refused

    /** How an operation with [effect] appears to agents when exposed this way, as [ServiceKernel] decides. */
    fun visibility(effect: Effect): McpVisibility = ServiceKernel.select().mcpVisibility(this, effect)
}

/** How this operation is offered to agents over MCP; [McpExposure.Hidden] unless it was declared otherwise. */
val Operation<*, *>.mcpExposure: McpExposure
    get() = service.mcpExposure(name)
