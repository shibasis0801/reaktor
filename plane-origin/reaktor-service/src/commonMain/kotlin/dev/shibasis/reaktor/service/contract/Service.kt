package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.core.framework.kSerializer
import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.HttpMethod
import dev.shibasis.reaktor.service.ServiceAccess
import dev.shibasis.reaktor.service.contract.mcp.McpPolicy
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
enum class DataClassification { Public, Internal, Personal, Sensitive, Secret }

@Serializable
enum class ConfirmationMode { None, Standard, Phrase, Presence }

@Serializable
enum class PrincipalKind { Anonymous, Agent, Service, Operator, Owner }

@Serializable
enum class CompatibilityLevel { Stable, Evolving, Experimental, Deprecated }

@Serializable
enum class IdempotencyMode { None, Natural, Keyed }

fun Idempotency.toMode(): IdempotencyMode = when (this) {
    Idempotency.None -> IdempotencyMode.None
    Idempotency.Natural -> IdempotencyMode.Natural
    Idempotency.Keyed -> IdempotencyMode.Keyed
}

fun IdempotencyMode.toIdempotency(): Idempotency = when (this) {
    IdempotencyMode.None -> Idempotency.None
    IdempotencyMode.Natural -> Idempotency.Natural
    IdempotencyMode.Keyed -> Idempotency.Keyed
}

@Serializable
data class OperationCompatibility(
    val since: String? = null,
    val deprecatedSince: String? = null,
    val replacedBy: String? = null,
    val stability: CompatibilityLevel = CompatibilityLevel.Stable,
) {
    init {
        since?.let { require(it.isNotBlank()) { "Compatibility since version cannot be blank" } }
        deprecatedSince?.let { require(it.isNotBlank()) { "Compatibility deprecatedSince version cannot be blank" } }
        replacedBy?.let { require(it.isNotBlank()) { "Compatibility replacedBy target cannot be blank" } }
    }
}

/**
 * Shared contract metadata for an operation across Service, Gate, and MCP descriptors.
 * All fields are optional and default to null so existing declarations remain unchanged on the wire.
 */
@Serializable
data class OperationMetadata(
    val idempotency: IdempotencyMode? = null,
    val dataClassification: DataClassification? = null,
    val confirmation: ConfirmationMode? = null,
    val purpose: String? = null,
    val permission: String? = null,
    val principal: PrincipalKind? = null,
    val compatibility: OperationCompatibility? = null,
) {
    init {
        purpose?.let { require(it.isNotBlank()) { "Operation purpose cannot be blank" } }
        permission?.let { require(it.isNotBlank()) { "Operation permission cannot be blank" } }
    }

    val isEmpty: Boolean
        get() = idempotency == null &&
            dataClassification == null &&
            confirmation == null &&
            purpose == null &&
            permission == null &&
            principal == null &&
            compatibility == null

    fun mergedWith(defaults: OperationMetadata): OperationMetadata = OperationMetadata(
        idempotency = idempotency ?: defaults.idempotency,
        dataClassification = dataClassification ?: defaults.dataClassification,
        confirmation = confirmation ?: defaults.confirmation,
        purpose = purpose ?: defaults.purpose,
        permission = permission ?: defaults.permission,
        principal = principal ?: defaults.principal,
        compatibility = compatibility ?: defaults.compatibility,
    )
}

private fun Callers.toPrincipalKind(): PrincipalKind = when (this) {
    Callers.Everyone -> PrincipalKind.Anonymous
    Callers.SignedIn -> PrincipalKind.Operator
    is Callers.Holding -> PrincipalKind.Operator
}

abstract class Service(val id: String, val version: Int = 1) {
    private val declared = LinkedHashMap<String, Operation<*, *>>()
    private val answered = LinkedHashMap<String, Operation<*, *>>()
    private val declaredBySlot = mutableListOf<Operation<*, *>>()
    private val answeredBySlot = mutableListOf<Operation<*, *>?>()
    private val byOpId = HashMap<UInt, Operation<*, *>>()
    private val declaredChannels = mutableListOf<Channel<*>>()
    private val exposures = HashMap<String, McpExposure>()
    private val operationMeta = HashMap<String, OperationMetadata>()

    internal val endpoint by lazy { ServerEndpoint() }
    internal val direct by lazy { Served(this) }

    var link: Link = Unlinked
        private set

    init {
        require(id.isNotBlank()) { "A service needs an id" }
    }

    open val access: ServiceAccess get() = ServiceAccess.Undeclared

    open val wire: Wire get() = Wire.Plain

    /**
     * True to answer callers with every failure's own message, unexpected ones included. Off by
     * default: an exception's text is written for the people running the service, not for whoever
     * is calling it. Deliberate rejections are disclosed either way; see [failureDisclosure].
     */
    open val discloseFailureDetails: Boolean get() = false

    /** How much of a failure callers are told. Override to [FailureDisclosure.StatusOnly] to hide rejections too. */
    open val failureDisclosure: FailureDisclosure
        get() = if (discloseFailureDetails) FailureDisclosure.Everything else FailureDisclosure.Rejections

    val operations: List<Operation<*, *>> get() = declared.values.toList()

    val channels: List<Channel<*>> get() = declaredChannels

    val answers: Set<String> get() = answered.keys

    fun operation(name: String): Operation<*, *>? = answered[name] ?: declared[name]

    /** How the operation named [name] is offered to agents over MCP. */
    fun mcpExposure(name: String): McpExposure = exposures[name] ?: McpExposure.Hidden

    /** Explicit metadata declared directly on the operation named [name], without service-level defaults. */
    fun declaredMetadata(name: String): OperationMetadata = operationMeta[name] ?: OperationMetadata()

    /** Effective contract metadata for [name], merging explicit annotations with operation and access defaults. */
    fun metadata(name: String): OperationMetadata = deriveOperationMetadata(this, name)

    /** Keep the service access rule even when explicit metadata names a different permission. */
    fun mcpPolicy(name: String, tenantId: String? = null): McpPolicy = McpPolicy(
        exposure = mcpExposure(name),
        metadata = metadata(name),
        tenantId = tenantId,
        callers = access.operations[name] ?: access.callers,
    )

    fun mcpTools(principal: McpPrincipal, tenantId: String? = null): List<Operation<*, *>> =
        operations.filter { mcpPolicy(it.name, tenantId).visibleTo(principal) }

    /** Discovery without a trusted host identity has only anonymous authority. */
    val mcpTools: List<Operation<*, *>> get() = mcpTools(McpPrincipal())

    /** O(1) dense slot lookup for F0/F1 fast paths and native FFI dispatch tables. */
    fun operationBySlot(slot: Int): Operation<*, *>? =
        if (slot in 0 until answeredBySlot.size) answeredBySlot[slot] ?: declaredBySlot[slot] else null

    /** O(1) deterministic FNV-1a opId lookup for binary Tier-1/2/3 wire framing. */
    fun operationById(opId: UInt): Operation<*, *>? = byOpId[opId]

    val shape: ContractShape by lazy { ContractShape.of(this) }

    val fingerprint: String get() = shape.fingerprint

    protected inline fun <reified In, reified Out> get(
        path: String,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> = call(Route(HttpMethod.GET, path), effect, idempotency, deadline, status, name, summary)

    protected inline fun <reified In, reified Out> post(
        path: String,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> = call(Route(HttpMethod.POST, path), effect, idempotency, deadline, status, name, summary)

    protected inline fun <reified In, reified Out> put(
        path: String,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> = call(Route(HttpMethod.PUT, path), effect, idempotency, deadline, status, name, summary)

    protected inline fun <reified In, reified Out> patch(
        path: String,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> = call(Route(HttpMethod.PATCH, path), effect, idempotency, deadline, status, name, summary)

    protected inline fun <reified In, reified Out> delete(
        path: String,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> = call(Route(HttpMethod.DELETE, path), effect, idempotency, deadline, status, name, summary)

    protected inline fun <reified In, reified Out> call(
        route: Route? = null,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> {
        val request = kSerializer<In>()
        val response = kSerializer<Out>()
        return Declares(name) { service, named -> Call(service, named, request, response, route, effect, idempotency, deadline, status, null, summary) }
    }

    protected inline fun <reified In, reified Out> stream(
        route: Route? = null,
        effect: Effect = Effect.LiveRead,
        name: String? = null,
        summary: String = "",
    ): Declares<Stream<In, Out>> {
        val request = kSerializer<In>()
        val element = kSerializer<Out>()
        return Declares(name) { service, named -> Stream(service, named, request, element, route, effect, null, summary) }
    }

    protected inline fun <reified In, reified Out> liveState(
        route: Route? = null,
        effect: Effect = Effect.LiveRead,
        name: String? = null,
        summary: String = "",
    ): Declares<Stream<In, Out>> {
        val request = kSerializer<In>()
        val element = kSerializer<Out>()
        return Declares(name) { service, named -> Stream(service, named, request, element, route, effect, null, summary, deltaSync = true) }
    }

    protected inline fun <reified In, reified Out> clientStream(
        route: Route? = null,
        effect: Effect = Effect.UnknownRemoteEffect,
        name: String? = null,
        summary: String = "",
    ): Declares<ClientStream<In, Out>> {
        val element = kSerializer<In>()
        val response = kSerializer<Out>()
        return Declares(name) { service, named -> ClientStream(service, named, element, response, route, effect, null, summary) }
    }

    protected inline fun <reified In, reified Out> bidiStream(
        route: Route? = null,
        effect: Effect = Effect.LiveRead,
        name: String? = null,
        summary: String = "",
    ): Declares<BidiStream<In, Out>> {
        val reqElement = kSerializer<In>()
        val respElement = kSerializer<Out>()
        return Declares(name) { service, named -> BidiStream(service, named, reqElement, respElement, route, effect, null, summary) }
    }

    protected inline fun <reified M> topic(
        name: String,
        delivery: Delivery = Delivery.AtLeastOnce,
        ordering: Ordering<M> = Ordering.None,
        capacity: Int = Channel.DefaultCapacity,
        overflow: Overflow = Overflow.Suspend,
        maxAttempts: Int = Channel.DefaultAttempts,
        deadLetter: Channel<M>? = null,
    ): Topic<M> = declare(Topic("$id/$name", kSerializer(), delivery, ordering, capacity, overflow, maxAttempts, deadLetter))

    protected inline fun <reified M> queue(
        name: String,
        delivery: Delivery = Delivery.AtLeastOnce,
        ordering: Ordering<M> = Ordering.None,
        capacity: Int = Channel.DefaultCapacity,
        overflow: Overflow = Overflow.Suspend,
        maxAttempts: Int = Channel.DefaultAttempts,
        deadLetter: Channel<M>? = null,
    ): Queue<M> = declare(Queue("$id/$name", kSerializer(), delivery, ordering, capacity, overflow, maxAttempts, deadLetter))

    protected inline fun <reified In, reified Out> binaryCall(
        requestCodec: BinaryCodec<In>,
        responseCodec: BinaryCodec<Out>,
        route: Route? = null,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> {
        val request = runCatching { kSerializer<In>() }
            .getOrElse { BinarySchemaSerializer("struct:${requestCodec.schemaDigest.toULong().toString(16)}") }
        val response = runCatching { kSerializer<Out>() }
            .getOrElse { BinarySchemaSerializer("struct:${responseCodec.schemaDigest.toULong().toString(16)}") }
        return Declares(name) { service, named ->
            Call(service, named, request, response, route, effect, idempotency, deadline, status, null, summary, requestCodec, responseCodec)
        }
    }

    /**
     * Non-reified binary call builder invoked by `reaktor-compiler-plugin` when lowering [call]
     * (or [get]/[post]/[put]/[patch]/[delete]) for `reaktor-struct` (`: Struct` / `DynamicStruct` / `Unit`).
     */
    protected fun <In, Out> binaryCallCompiled(
        requestCodec: BinaryCodec<In>,
        responseCodec: BinaryCodec<Out>,
        requestSchemaName: String,
        responseSchemaName: String,
        route: Route? = null,
        effect: Effect = Effect.UnknownRemoteEffect,
        idempotency: Idempotency = Idempotency.None,
        deadline: Duration? = null,
        status: Int = 200,
        name: String? = null,
        summary: String = "",
    ): Declares<Call<In, Out>> {
        val request = BinarySchemaSerializer<In>(requestSchemaName)
        val response = BinarySchemaSerializer<Out>(responseSchemaName)
        return Declares(name) { service, named ->
            Call(service, named, request, response, route, effect, idempotency, deadline, status, null, summary, requestCodec, responseCodec)
        }
    }

    /**
     * Non-reified binary stream builder invoked by `reaktor-compiler-plugin` when lowering [stream]
     * for `reaktor-struct` (`: Struct` / `DynamicStruct` / `Unit`).
     */
    protected fun <In, Out> binaryStreamCompiled(
        requestCodec: BinaryCodec<In>,
        elementCodec: BinaryCodec<Out>,
        requestSchemaName: String,
        elementSchemaName: String,
        route: Route? = null,
        effect: Effect = Effect.LiveRead,
        name: String? = null,
        summary: String = "",
    ): Declares<Stream<In, Out>> {
        val request = BinarySchemaSerializer<In>(requestSchemaName)
        val element = BinarySchemaSerializer<Out>(elementSchemaName)
        return Declares(name) { service, named ->
            Stream(service, named, request, element, route, effect, null, summary, null, requestCodec, elementCodec, deltaSync = false)
        }
    }

    protected fun <In, Out> binaryLiveStateCompiled(
        requestCodec: BinaryCodec<In>,
        elementCodec: BinaryCodec<Out>,
        requestSchemaName: String,
        elementSchemaName: String,
        route: Route? = null,
        effect: Effect = Effect.LiveRead,
        name: String? = null,
        summary: String = "",
    ): Declares<Stream<In, Out>> {
        val request = BinarySchemaSerializer<In>(requestSchemaName)
        val element = BinarySchemaSerializer<Out>(elementSchemaName)
        return Declares(name) { service, named ->
            Stream(service, named, request, element, route, effect, null, summary, null, requestCodec, elementCodec, deltaSync = true)
        }
    }

    protected fun <In, Out> binaryClientStreamCompiled(
        elementCodec: BinaryCodec<In>,
        responseCodec: BinaryCodec<Out>,
        elementSchemaName: String,
        responseSchemaName: String,
        route: Route? = null,
        effect: Effect = Effect.UnknownRemoteEffect,
        name: String? = null,
        summary: String = "",
    ): Declares<ClientStream<In, Out>> {
        val element = BinarySchemaSerializer<In>(elementSchemaName)
        val response = BinarySchemaSerializer<Out>(responseSchemaName)
        return Declares(name) { service, named ->
            ClientStream(service, named, element, response, route, effect, null, summary, elementCodec, responseCodec)
        }
    }

    protected fun <In, Out> binaryBidiStreamCompiled(
        reqElementCodec: BinaryCodec<In>,
        respElementCodec: BinaryCodec<Out>,
        reqSchemaName: String,
        respSchemaName: String,
        route: Route? = null,
        effect: Effect = Effect.LiveRead,
        name: String? = null,
        summary: String = "",
    ): Declares<BidiStream<In, Out>> {
        val reqElement = BinarySchemaSerializer<In>(reqSchemaName)
        val respElement = BinarySchemaSerializer<Out>(respSchemaName)
        return Declares(name) { service, named ->
            BidiStream(service, named, reqElement, respElement, route, effect, null, summary, reqElementCodec, respElementCodec)
        }
    }

    protected fun <In, Out> Call<In, Out>.handle(block: suspend (In) -> Out): Call<In, Out> = answer(answering(block, fast = false))

    /**
     * Registers a suspending handler that does not inspect ambient coroutine-context [exchange],
     * enabling Rung F1 fast-path dispatch when no interceptors apply.
     */
    protected fun <In, Out> Call<In, Out>.handleFast(block: suspend (In) -> Out): Call<In, Out> = answer(answering(block, fast = true))

    /**
     * Registers a non-suspending zero-allocation handler enabling Rung F0 ([Call.callSync] /
     * [DirectCallHandle]) direct invocation alongside suspending [Call.invoke].
     */
    protected fun <In, Out> Call<In, Out>.handleSync(block: (In) -> Out): Call<In, Out> = answer(answeringSync(block))

    protected fun <In, Out> Stream<In, Out>.handle(block: (In) -> Flow<Out>): Stream<In, Out> = answer(answering(block))

    protected fun <In, Out> Stream<In, Out>.handleOpening(block: suspend (In) -> Flow<Out>): Stream<In, Out> =
        answer(answeringOpening(block))

    protected fun <In, Out> ClientStream<In, Out>.handle(block: suspend (Flow<In>) -> Out): ClientStream<In, Out> =
        answer(answering(block))

    protected fun <In, Out> BidiStream<In, Out>.handle(block: (Flow<In>) -> Flow<Out>): BidiStream<In, Out> =
        answer(answering(block))

    protected inline fun <reified S : Service> inProcess(): S = link.served?.service as? S
        ?: throw UnsupportedOperationException("$id serves this member only in-process, and a ${link.transport} link cannot carry it")

    internal fun bind(link: Link) {
        check(this.link === Unlinked) { "$id is already linked over ${this.link.transport}" }
        this.link = link
    }

    /**
     * Registers [operation]. Its 32-bit FNV opId addresses it on binary wires and native dispatch
     * tables, so two names hashing alike would silently route one operation's calls to the other;
     * that is refused here, when the service is declared, rather than discovered in production.
     */
    @PublishedApi
    internal fun <O : Operation<*, *>> declare(operation: O): O {
        val clash = byOpId[operation.opId]
        require(clash == null || clash.name == operation.name) {
            "Service '$id' cannot tell '${clash?.name}' from '${operation.name}': " +
                "both have opId ${operation.opId}. Rename one."
        }
        require(declared.put(operation.name, operation) == null) { "Service '$id' declares '${operation.name}' twice" }
        operation.slotIndex = declaredBySlot.size
        declaredBySlot += operation
        answeredBySlot += null
        byOpId[operation.opId] = operation
        return operation
    }

    @PublishedApi
    internal fun <C : Channel<*>> declare(channel: C): C {
        require(declaredChannels.none { it.id == channel.id }) { "Service '$id' declares channel '${channel.id}' twice" }
        declaredChannels += channel
        return channel
    }

    internal fun expose(operation: Operation<*, *>, exposure: McpExposure) {
        require(exposure.admits(operation.effect)) {
            "${operation.id} has effect ${operation.effect}, which cannot be exposed to agents as $exposure"
        }
        val existingMeta = operationMeta[operation.name]
        require(exposure != McpExposure.Confirm || existingMeta?.confirmation != ConfirmationMode.None) {
            "${operation.id} requires MCP confirmation and cannot declare ConfirmationMode.None"
        }
        if (exposure == McpExposure.Hidden) exposures.remove(operation.name) else exposures[operation.name] = exposure
    }

    internal fun annotate(operation: Operation<*, *>, metadata: OperationMetadata) {
        require(mcpExposure(operation.name) != McpExposure.Confirm || metadata.confirmation != ConfirmationMode.None) {
            "${operation.id} requires MCP confirmation and cannot declare ConfirmationMode.None"
        }
        if (metadata.isEmpty) operationMeta.remove(operation.name) else operationMeta[operation.name] = metadata
    }

    private fun <O : Operation<*, *>> answer(operation: O): O {
        require(operation.service === this) { "${operation.id} belongs to another instance of '$id'" }
        answered[operation.name] = operation
        val slot = operation.slotIndex.takeIf { it >= 0 } ?: declared[operation.name]?.slotIndex ?: -1
        if (slot in 0 until answeredBySlot.size) {
            operation.slotIndex = slot
            answeredBySlot[slot] = operation
        }
        byOpId[operation.opId] = operation
        return operation
    }

    override fun toString(): String = "Service($id@$fingerprint)"
}

infix fun <S : Service> S.over(link: Link): S = apply { bind(link) }

private fun deriveOperationMetadata(service: Service, name: String): OperationMetadata {
    val op = service.operation(name)
    val callers = service.access.operations[name] ?: service.access.callers
    val defaults = OperationMetadata(
        idempotency = op?.idempotency?.toMode(),
        confirmation = ConfirmationMode.Standard.takeIf { service.mcpExposure(name) == McpExposure.Confirm },
        permission = (callers as? Callers.Holding)?.permission,
        principal = callers?.toPrincipalKind(),
    )
    return service.declaredMetadata(name).mergedWith(defaults)
}

class Declares<O : Operation<*, *>> @PublishedApi internal constructor(
    private val name: String?,
    private val exposure: McpExposure = McpExposure.Hidden,
    private val metadata: OperationMetadata = OperationMetadata(),
    private val create: (Service, String) -> O,
) : PropertyDelegateProvider<Service, ReadOnlyProperty<Service, O>> {
    override fun provideDelegate(thisRef: Service, property: KProperty<*>): ReadOnlyProperty<Service, O> {
        val operation = thisRef.declare(create(thisRef, name ?: property.name))
        thisRef.expose(operation, exposure)
        if (!metadata.isEmpty) thisRef.annotate(operation, metadata)
        return ReadOnlyProperty { _, _ -> operation }
    }

    /** Offers this operation to agents as an MCP tool: `val search by get<Q, R>(...) mcp McpExposure.Read`. */
    infix fun mcp(exposure: McpExposure): Declares<O> = Declares(name, exposure, metadata, create)

    /** Attaches explicit contract metadata to this operation, preserving previously declared fields as defaults. */
    infix fun contract(metadata: OperationMetadata): Declares<O> =
        Declares(name, exposure, metadata.mergedWith(this.metadata), create)
}

/** Effective contract metadata declared on or derived for this operation. */
val Operation<*, *>.metadata: OperationMetadata
    get() = service.metadata(name)

object Unlinked : Link() {
    override val transport: String get() = "none"

    override suspend fun <In, Out> call(operation: Call<In, Out>, request: In): Out = throw unanswered(operation)

    override fun <In, Out> stream(operation: Stream<In, Out>, request: In): Flow<Out> = throw unanswered(operation)

    override suspend fun <In, Out> clientStream(operation: ClientStream<In, Out>, requests: Flow<In>): Out = throw unanswered(operation)

    override fun <In, Out> bidiStream(operation: BidiStream<In, Out>, requests: Flow<In>): Flow<Out> = throw unanswered(operation)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out = throw unanswered(operation)

    private fun unanswered(operation: Operation<*, *>) = Unavailable("${operation.id} is not answered by ${operation.service::class.simpleName ?: operation.service.id}", 501)
}
