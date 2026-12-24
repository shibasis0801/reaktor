package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.ContainerNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.RouteNode
import dev.shibasis.reaktor.graph.core.node.awaitConnected
import dev.shibasis.reaktor.graph.core.shape
import dev.shibasis.reaktor.graph.core.shapes
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.registerConsumer
import dev.shibasis.reaktor.portgraph.port.registerProvider
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.ServiceSpan
import dev.shibasis.reaktor.service.SpanBuffer
import dev.shibasis.reaktor.service.SpanSink
import dev.shibasis.reaktor.service.TraceContext
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Interceptors
import dev.shibasis.reaktor.service.contract.Spans
import dev.shibasis.reaktor.service.installHttpTracing
import dev.shibasis.reaktor.telemetry.Analytics
import dev.shibasis.reaktor.telemetry.AnalyticsSink
import dev.shibasis.reaktor.telemetry.SinkAnalyticsAdapter
import dev.shibasis.reaktor.telemetry.export.ClientOperations
import dev.shibasis.reaktor.telemetry.export.createClientServiceTelemetry
import dev.shibasis.reaktor.telemetry.port.PortSemantics
import dev.shibasis.reaktor.telemetry.port.PortTelemetryInterceptor
import dev.shibasis.reaktor.telemetry.port.ReaktorAttributes
import dev.shibasis.reaktor.telemetry.port.TelemetryFacet
import dev.shibasis.reaktor.telemetry.port.TelemetryPlan
import dev.shibasis.reaktor.telemetry.port.TracePolicy
import dev.shibasis.reaktor.telemetry.port.instrumentPorts
import dev.shibasis.reaktor.telemetry.port.telemetry
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.createSpanContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AnalyticsDeliveryBinding<Accounts : Any>(
    val app: AnalyticsApp,
    val session: ApplicationSession,
    val environment: () -> String,
    val build: () -> String,
    val origins: () -> List<String>,
    val enabled: () -> Boolean,
    val journal: () -> Boolean,
    val accounts: Type,
    val accountsKey: String,
    val account: suspend (Accounts) -> AnalyticsAccount?,
    val ingest: () -> Call<EventBatch, EventsAccepted>,
    val anonymousIngest: () -> Call<AnonymousAnalyticsBatch, EventsAccepted>,
    val linkIdentity: () -> Call<AnonymousAnalyticsLink, EventsAccepted>,
    val queue: () -> AnalyticsQueueStore,
    val provided: Type,
    val interceptors: () -> List<Interceptor>,
)

@OptIn(ExperimentalApi::class)
open class AnalyticsDelivery<Accounts : Any>(graph: Graph, real: Flow<Boolean>, private val binding: AnalyticsDeliveryBinding<Accounts>) :
    BasicNode(graph), AnalyticsSink, SpanSink {
    companion object {
        private val active = MutableStateFlow<Map<String, AnalyticsDelivery<*>>>(emptyMap())
        fun forActivation(id: String?): AnalyticsDelivery<*>? = id?.let { active.value[it] }
    }

    private val enabled = binding.enabled()
    private val accountSource = registerConsumer<Accounts>(Key(binding.accountsKey), binding.accounts)
    private val ingest by consumes(binding.ingest())
    private val anonymousIngest by consumes(binding.anonymousIngest())
    private val linkIdentity by consumes(binding.linkIdentity())
    private val realBackend = real.stateIn(coroutineScope, SharingStarted.Eagerly, false)
    val sink = HttpAnalyticsSink(binding.app, binding.session, binding.environment, {
        check(realBackend.value)
        accountSource.awaitConnected()
        binding.account(accountSource())
    }, scope = coroutineScope, store = binding.queue(), enabled = enabled, ingest = { request -> ingest.consumer.awaitConnected(); ingest(request) },
        anonymousIngest = { request -> check(realBackend.value); anonymousIngest.consumer.awaitConnected(); anonymousIngest(request) },
        linkIdentity = { request -> check(realBackend.value); linkIdentity.consumer.awaitConnected(); linkIdentity(request) })
    private val telemetry = createClientServiceTelemetry("${binding.app.name}-client", this)
    private val subjects = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())
    private val attemptedGraphs = MutableStateFlow(emptySet<String>())
    val userPaths = ClientOperations(telemetry, {
        mapOf(ReaktorAttributes.ContractId to "${binding.app.name}.ui",
            ServiceCall.SessionAttribute to binding.session.currentSessionId(),
            ServiceCall.EnvironmentAttribute to binding.environment(),
            ServiceCall.BuildAttribute to binding.build(),
            ReaktorAttributes.ActivationId to id.toString())
    }, enabled = { enabled })
    val pathJournal = SpanBuffer(4096)

    fun userPathSubject(node: Node): Map<String, String> {
        subjects.value[node.id.toString()]?.let { return it }
        refreshSubjects()
        return subjects.value[node.id.toString()].orEmpty()
    }

    private fun refreshSubjects() {
        val shape = graph.shape()
        subjects.value = shape.nodes.associate { node -> node.id to mapOf(
            ReaktorAttributes.NodeId to node.definitionId,
            ServiceCall.GraphAttribute to shape.definitionDigest,
        ) }
    }
    private val defaults = TelemetryFacet(TracePolicy.Spans, PortSemantics.Request)
    private val interceptor = PortTelemetryInterceptor(
        telemetry.tracerProvider.getTracer("reaktor", "1.0.0"),
        activationId = id.toString(),
        defaults = defaults,
        openTelemetry = telemetry,
        callAttributes = { mapOf(ServiceCall.SessionAttribute to binding.session.currentSessionId(),
            ServiceCall.EnvironmentAttribute to binding.environment(),
            ServiceCall.BuildAttribute to binding.build()) },
    )
    private var plan: TelemetryPlan? = null
    val analyticsDelivery = registerProvider(Key("analyticsDelivery"), binding.provided, this)
    val health get() = sink.health
    private val adapter = SinkAnalyticsAdapter(listOf(this))
    private val previous = Feature.Analytics
    private val removeRecorder: () -> Unit = if (enabled) Interceptors.install(Spans("${binding.app.name}-client", this) {
        mapOf(ServiceCall.EnvironmentAttribute to binding.environment(), ServiceCall.BuildAttribute to binding.build())
    }) else ({})

    private val removeHttpTracing: () -> Unit = if (enabled) installHttpTracing("${binding.app.name}-client", this,
        owns = { call -> call?.attributes?.get(ReaktorAttributes.ActivationId) == id.toString() }, origins = binding.origins) {
        mapOf(ServiceCall.SessionAttribute to binding.session.currentSessionId(),
            ServiceCall.EnvironmentAttribute to binding.environment(),
            ServiceCall.BuildAttribute to binding.build())
    } else ({})

    private val removeInterceptors: () -> Unit = if (enabled) binding.interceptors().map(Interceptors::install).let { removals ->
        { removals.forEach { it() } }
    } else ({})

    init {
        ingest.consumer.telemetry(TelemetryFacet(TracePolicy.Off, PortSemantics.Request))
        anonymousIngest.consumer.telemetry(TelemetryFacet(TracePolicy.Off, PortSemantics.Request))
        linkIdentity.consumer.telemetry(TelemetryFacet(TracePolicy.Off, PortSemantics.Request))
        Feature.Analytics = adapter
        active.update { it + (id.toString() to this) }
    }

    fun observe() {
        if (!enabled) return
        instrument()
        coroutineScope.launch { graph.shapes().collect { sink.retainGraph(it); instrument() } }
        coroutineScope.launch {
            graph.visibleScreens().filterNotNull().distinctUntilChanged().collect { (screen, params) ->
                binding.session.recordRoute(screen)
                logEvent(AnalyticsEvents.SCREEN_VIEW, mapOf(AnalyticsKeys.SCREEN to screen))
                screenViewed(screen, params)
            }
        }
    }

    protected open fun screenViewed(screen: String, params: Map<String, String>) {}

    fun instrument() {
        if (!enabled || !coroutineScope.isActive) return
        refreshSubjects()
        plan?.uninstall()
        plan = instrumentPorts(graph, interceptor, defaults)
    }

    override fun logEvent(name: String, parameters: Map<String, Any>?) {
        if (enabled && realBackend.value) sink.logEvent(name, parameters)
    }

    val securitySpans = SpanSink { span ->
        if (enabled) {
            val subject = subjects.value[span.node] ?: run { refreshSubjects(); subjects.value[span.node].orEmpty() }
            record(span.copy(island = "${binding.app.name}-client", applicationSession = binding.session.currentSessionId(),
                environment = binding.environment(), build = binding.build(),
                node = subject[ReaktorAttributes.NodeId].orEmpty(), graphDigest = subject[ServiceCall.GraphAttribute].orEmpty(),
                activation = id.toString()))
            securityEvent(span)
        }
    }

    protected open fun securityEvent(span: ServiceSpan) {}

    override fun record(span: ServiceSpan) {
        if (!enabled) return
        if (binding.journal()) pathJournal.record(span)
        if (realBackend.value) {
            if (span.graphDigest.isNotBlank() && !sink.hasGraph(span.graphDigest) &&
                span.graphDigest !in attemptedGraphs.getAndUpdate { it + span.graphDigest }) sink.retainGraph(graph.shape())
            sink.record(span)
        }
    }

    fun messageCheckpoint(node: Node, operation: String, parent: TraceContext): String {
        if (!enabled) return parent.traceparent
        val subject = userPathSubject(node)
        val context = createSpanContext(parent.traceId, parent.spanId) { isSampled = parent.sampled }
        val span = telemetry.tracerProvider.getTracer("${binding.app.name}.messaging", "1.0.0").startSpan(
            operation, spanKind = if (operation == "message.receive") SpanKind.CONSUMER else SpanKind.INTERNAL,
            parentContext = rootContext().storeSpanContext(context),
        ) {
            setStringAttribute(ReaktorAttributes.ContractId, "${binding.app.name}.messaging")
            setStringAttribute(ReaktorAttributes.NodeId, subject[ReaktorAttributes.NodeId].orEmpty())
            setStringAttribute(ServiceCall.GraphAttribute, subject[ServiceCall.GraphAttribute].orEmpty())
            setStringAttribute(ServiceCall.SessionAttribute, binding.session.currentSessionId())
            setStringAttribute(ServiceCall.EnvironmentAttribute, binding.environment())
            setStringAttribute(ServiceCall.BuildAttribute, binding.build())
            setStringAttribute(ReaktorAttributes.ActivationId, id.toString())
        }
        span.setStatus(StatusData.Ok)
        span.end()
        return TraceContext(span.spanContext.traceId, span.spanContext.spanId, span.spanContext.traceFlags.isSampled).traceparent
    }

    override fun close() {
        active.update { it - id.toString() }
        plan?.uninstall()
        plan = null
        removeRecorder()
        removeHttpTracing()
        removeInterceptors()
        if (Feature.Analytics === adapter) Feature.Analytics = previous
        super.close()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun Graph.visibleScreens(): Flow<Pair<String, Map<String, String>>?> = backStack.top.flatMapLatest { entry ->
    val route = entry?.edge?.end as? RouteNode<*, *> ?: return@flatMapLatest flowOf(null)
    val container = nodes.filterIsInstance<ContainerNode>().firstOrNull { it.route === route }
        ?: return@flatMapLatest flowOf(route.pattern.original.replace(Placeholder, ":$1") to entry.payload.routeParams.toMap())
    merge(*container.changes.toTypedArray()).map { }.onStart { emit(Unit) }.flatMapLatest {
        container.graphs.firstOrNull(container::shows)?.visibleScreens() ?: flowOf(null)
    }
}

private val Placeholder = Regex("""\{(\w+)\}""")
