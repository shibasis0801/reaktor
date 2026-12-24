package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.Database
import dev.shibasis.reaktor.db.core.ObjectState
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.definitionArtifact
import dev.shibasis.reaktor.service.ServiceSpan
import dev.shibasis.reaktor.service.SpanSink
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.CallMetadata
import dev.shibasis.reaktor.telemetry.AnalyticsSink
import dev.shibasis.reaktor.telemetry.Crashlytics
import dev.shibasis.reaktor.telemetry.TelemetryIdentity
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock
import kotlin.uuid.Uuid

@Serializable
private data class StoredGraphDefinitions(
    val definitions: List<GraphShape> = emptyList(),
)

data class AnalyticsDeliveryHealth(
    val queued: Int = 0,
    val buffered: Int = 0,
    val dropped: Long = 0,
    val failedBatches: Long = 0,
    val persistenceFailures: Long = 0,
    val restored: Boolean = false,
    val durable: Boolean = false,
    val retryDeduplicationBlocks: Int = 0,
    val blockedReason: String? = null,
    val nextAttemptAtMillis: Long? = null,
)

class HttpAnalyticsSink(
    private val app: AnalyticsApp,
    private val sessionContext: ApplicationSession,
    private val environment: () -> String,
    private val account: suspend () -> AnalyticsAccount?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val batchSize: Int = 50,
    private val flushIntervalMs: Long = 30_000L,
    private val maxRetries: Int = 3,
    private val initialBackoffMs: Long = 1_000L,
    private val store: AnalyticsQueueStore,
    private val ingest: suspend (EventBatch) -> EventsAccepted,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val enabled: Boolean = true,
    private val anonymousIngest: (suspend (AnonymousAnalyticsBatch) -> EventsAccepted)? = null,
    private val linkIdentity: (suspend (AnonymousAnalyticsLink) -> EventsAccepted)? = null,
    private val persistDebounceMs: Long = defaultPersistDebounceMs(flushIntervalMs, initialBackoffMs),
) : AnalyticsSink, SpanSink {
    private val mutex = Mutex()
    private var snapshot = AnalyticsQueueSnapshot()
    private val incoming = Channel<AnalyticsEvent>(AnalyticsQueueStore.MaxRetained - 1)
    private val flushSignal = Channel<Unit>(Channel.CONFLATED)
    private val persistSignal = Channel<Unit>(Channel.CONFLATED)
    private val graphPersistSignal = Channel<Unit>(Channel.CONFLATED)
    private var blockedAdmission: Triple<String?, String, Int>? = null
    private var attemptedDelivery = false
    private var dirty = false
    private var unpersistedEvents = 0
    private var graphDefinitionsDirty = false
    private val definitions = MutableStateFlow<List<GraphShape>>(emptyList())
    private val uploadedDefinitions = mutableSetOf<Pair<String, String>>()

    fun retainGraph(shape: GraphShape) {
        if (!enabled) return
        if (definitions.value.any { it.definitionDigest == shape.definitionDigest }) return
        val canonical = runCatching { shape.definitionArtifact() }.getOrNull() ?: return
        if (json.encodeToString(GraphShape.serializer(), canonical).encodeToByteArray().size > MaximumGraphBytes) return
        definitions.update { (listOf(canonical) + it).distinctBy { graph -> graph.definitionDigest }.take(8) }
        graphDefinitionsDirty = true
        graphPersistSignal.trySend(Unit)
    }

    val graphDefinitions: List<GraphShape> get() = definitions.value
    internal fun hasGraph(digest: String) = definitions.value.any { it.definitionDigest == digest }
    val health: StateFlow<AnalyticsDeliveryHealth>
        field = MutableStateFlow(AnalyticsDeliveryHealth())

    init {
        require(
            batchSize in 1..50 &&
                flushIntervalMs > 0 &&
                maxRetries in 1..3 &&
                initialBackoffMs > 0 &&
                persistDebounceMs >= 0,
        )
        if (enabled) {
            val ready = scope.async { restore() }
            scope.launch {
                ready.await()
                drainIncoming()
            }
            if (persistDebounceMs > 0L) {
                scope.launch {
                    ready.await()
                    for (signal in persistSignal) {
                        delay(persistDebounceMs)
                        mutex.withLock { if (dirty) persist() }
                    }
                }
            }
            scope.launch {
                ready.await()
                for (signal in graphPersistSignal) persistGraphDefinitions()
            }
            scope.launch {
                ready.await()
                while (true) {
                    delay(flushIntervalMs)
                    flush()
                }
            }
            scope.launch {
                ready.await()
                for (signal in flushSignal) ship()
            }
        }
    }

    private suspend fun drainIncoming() {
        for (event in incoming) {
            var queued = enqueue(event)
            var immediate = shouldFlushImmediately(event, queued)
            var drained = 1
            while (drained < PersistBatchThreshold) {
                val next = incoming.tryReceive().getOrNull() ?: break
                queued = enqueue(next)
                if (shouldFlushImmediately(next, queued)) immediate = true
                drained++
            }
            if (persistDebounceMs == 0L || unpersistedEvents >= PersistBatchThreshold) {
                mutex.withLock { if (dirty) persist() }
            }
            if (immediate) {
                flush()
            } else if (persistDebounceMs > 0L && dirty) {
                persistSignal.trySend(Unit)
            }
        }
    }

    private fun shouldFlushImmediately(event: AnalyticsEvent, queued: Int): Boolean =
        queued >= batchSize || event.anonymous != null || event.name in Departures

    private fun graphDefinitionsState(): ObjectState<StoredGraphDefinitions>? =
        Feature.Database?.store("analytics")?.state(GRAPH_DEFINITIONS_KEY)

    private suspend fun persistGraphDefinitions() {
        val target = graphDefinitionsState() ?: return
        if (!graphDefinitionsDirty) return
        val current = definitions.value
        graphDefinitionsDirty = false
        runCatchingCancellable {
            target.set(StoredGraphDefinitions(current))
        }.onFailure {
            graphDefinitionsDirty = true
        }
    }

    override fun logEvent(name: String, parameters: Map<String, Any>?) {
        if (!enabled) return
        if (!Regex("[a-z][a-z0-9_]{0,63}").matches(name)) {
            health.update { it.copy(dropped = it.dropped + 1) }
            return
        }
        sessionContext.withAnalyticsIdentity { person, install ->
        if (anonymousIngest != null && person == null && name !in app.preAuthEvents) return@withAnalyticsIdentity
        val event = AnalyticsEvent(
            name = name,
            ts = Clock.System.now().toEpochMilliseconds(),
            sessionId = sessionContext.currentSessionId(),
            screen = (parameters?.get(AnalyticsKeys.SCREEN) as? String)?.boundedIdentity(),
            appVersion = sessionContext.appVersion?.take(96),
            platform = sessionContext.platform?.boundedIdentity(),
            geoCell = sessionContext.geoCell?.boundedIdentity(),
            props = parameters?.toJsonProps(app.properties).orEmpty(),
            userId = person,
            environment = environment(),
            anonymous = if (anonymousIngest != null && person == null) AnonymousEventIdentity(install.id, install.firstOpenMillis, install.firstOpenEventId) else null,
        )
        offer(event)
        }
    }

    override fun record(span: ServiceSpan) {
        if (!enabled) return
        if (span.contract in app.contracts) return
        if (anonymousIngest != null && sessionContext.currentUserId() == null) return
        if (span.applicationSession != sessionContext.currentSessionId() || !app.acceptsClientSpan(span, environment(), span.applicationSession)) {
            health.update { it.copy(dropped = it.dropped + 1) }
            return
        }
        offer(AnalyticsEvent(name = AnalyticsEvents.CLIENT_SERVICE_SPAN, ts = span.startedMillis,
            sessionId = span.applicationSession, userId = sessionContext.currentUserId(),
            environment = environment(), span = span))
    }

    private fun offer(event: AnalyticsEvent) {
        if (json.encodeToString(AnalyticsEvent.serializer(), event).encodeToByteArray().size > MaxEventBytes) {
            health.update { it.copy(dropped = it.dropped + 1) }
            return
        }
        health.update { it.copy(buffered = it.buffered + 1, durable = false) }
        if (incoming.trySend(event).isFailure) {
            health.update { it.copy(buffered = it.buffered - 1, dropped = it.dropped + 1) }
        }
    }

    fun flush() { if (enabled) flushSignal.trySend(Unit) }

    private suspend fun restore() {
        sessionContext.restore()
        while (true) {
            try {
                val loaded = store.load()
                val separateGraphs = runCatchingCancellable {
                    graphDefinitionsState()?.get()?.definitions
                }.getOrNull().orEmpty()
                (separateGraphs + loaded.graphDefinitions).take(8).forEach(::retainGraph)
                if (loaded.graphDefinitions.isNotEmpty() || graphDefinitionsDirty) {
                    persistGraphDefinitions()
                }
                val now = Clock.System.now().toEpochMilliseconds()
                val retained = loaded.events.filter {
                    it.environment in setOf("dev", "prod") &&
                        it.ts in (now - RetentionMs)..(now + 60_000) &&
                        (anonymousIngest == null || it.userId != null || it.anonymous != null)
                }.take(AnalyticsQueueStore.MaxRetained)
                snapshot = loaded.copy(
                    installation = loaded.installation.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,96}")) }
                        ?: Uuid.random().toString(),
                    events = retained,
                    inFlightIds = loaded.inFlightIds.takeIf { ids ->
                        ids.isNotEmpty() && ids == retained.take(ids.size).map { it.id }
                    }.orEmpty(),
                )
                health.update {
                    it.copy(
                        queued = retained.size,
                        dropped = it.dropped + loaded.dropped + loaded.events.size - retained.size,
                        failedBatches = loaded.failedBatches,
                        persistenceFailures = it.persistenceFailures + loaded.persistenceFailures,
                        restored = true,
                        durable = false,
                    )
                }
                if (anonymousIngest != null) {
                    val install = sessionContext.currentAnonymousIdentity()
                    if (!install.firstOpenAccepted) {
                        mutex.withLock {
                            ensureFirstOpen(
                                AnonymousEventIdentity(install.id, install.firstOpenMillis, install.firstOpenEventId),
                            )
                        }
                    }
                }
                mutex.withLock { persist() }
                flush()
                return
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                health.update { it.copy(persistenceFailures = it.persistenceFailures + 1, durable = false) }
                delay(initialBackoffMs)
            }
        }
    }

    private suspend fun enqueue(incoming: AnalyticsEvent): Int {
        val session = sessionContext.canonical(incoming.sessionId)
        val adopted = incoming.anonymous?.let { sessionContext.canonicalAnonymous(it.id) }
        val normalized = if (adopted == null) {
            incoming
        } else {
            incoming.copy(
                anonymous = AnonymousEventIdentity(adopted.id, adopted.firstOpenMillis, adopted.firstOpenEventId),
            )
        }
        val event = if (session == normalized.sessionId) {
            normalized
        } else {
            normalized.copy(sessionId = session, span = normalized.span?.copy(applicationSession = session))
        }
        return mutex.withLock {
            health.update { it.copy(buffered = it.buffered - 1) }
            val stranded = snapshot.events.filter {
                it.environment != event.environment ||
                    it.userId != null && it.userId != event.userId && (anonymousIngest != null || event.userId != null)
            }
            if (stranded.isNotEmpty()) {
                health.update { it.copy(dropped = it.dropped + stranded.size, retryDeduplicationBlocks = 0) }
                snapshot = snapshot.copy(events = snapshot.events - stranded.toSet(), inFlightIds = emptyList())
            }
            if (anonymousIngest == null && event.userId != null && snapshot.events.any { it.userId == null }) {
                snapshot = snapshot.copy(
                    events = snapshot.events.map { if (it.userId == null) it.copy(userId = event.userId) else it },
                )
            }
            event.anonymous?.let { ensureFirstOpen(it) }
            val attributed = event.span?.let { span ->
                val identity = TelemetryIdentity(
                    app.name,
                    snapshot.installation,
                    sessionContext.platform ?: "unknown",
                )
                val observed = identity.attribute(span)
                event.copy(span = observed)
            } ?: event
            if (json.encodeToString(AnalyticsEvent.serializer(), attributed).encodeToByteArray().size > MaxEventBytes) {
                health.update { it.copy(dropped = it.dropped + 1, durable = false) }
                dirty = true
                unpersistedEvents++
                return@withLock snapshot.events.size
            }
            attributed.span?.takeIf { it.status >= 400 || it.parentId.isBlank() }?.let { span ->
                runCatching { Feature.Crashlytics?.logSpan(span) }
            }
            if (snapshot.events.size == AnalyticsQueueStore.MaxRetained) {
                health.update { it.copy(dropped = it.dropped + 1, durable = false) }
            } else {
                snapshot = snapshot.copy(events = snapshot.events + attributed)
                health.update { it.copy(queued = snapshot.events.size, durable = false) }
            }
            dirty = true
            unpersistedEvents++
            snapshot.events.size
        }
    }

    private fun ensureFirstOpen(identity: AnonymousEventIdentity) {
        if (snapshot.events.any { it.id == identity.firstOpenEventId }) return
        if (identity.firstOpenMillis < nowMillis() - AnonymousDeliveryWindowMillis) return
        val current = sessionContext.currentAnonymousIdentity()
        if (identity.id == current.id && current.firstOpenAccepted) return
        if (snapshot.events.size >= AnalyticsQueueStore.MaxRetained) return
        val firstOpen = AnalyticsEvent(AnalyticsEvents.FIRST_OPEN, identity.firstOpenMillis,
            sessionContext.currentSessionId(), appVersion = sessionContext.appVersion,
            platform = sessionContext.platform, id = identity.firstOpenEventId,
            environment = environment(), anonymous = identity)
        snapshot = snapshot.copy(events = snapshot.events + firstOpen)
        health.update { it.copy(queued = snapshot.events.size, durable = false) }
    }

    private suspend fun linkCurrentIdentity(user: AnalyticsAccount?): Boolean {
        if (anonymousIngest == null) return true
        val person = user?.id ?: return false
        val (currentPerson, install) = sessionContext.withAnalyticsIdentity { current, identity -> current to identity }
        if (person != currentPerson || install.firstOpenDeliverable(nowMillis())) return false
        val pending = install.pendingLink(person) ?: return true
        if (health.value.buffered != 0 || mutex.withLock { snapshot.events.any { it.anonymous?.id == install.id } }) return false
        val link = linkIdentity ?: return false
        withContext(CallMetadata(user.headers())) { link(pending) }
        sessionContext.acknowledgeAnonymousLink(install.id, person)
        return true
    }

    private suspend fun ship() {
        while (true) {
            val batch = mutex.withLock {
                val now = Clock.System.now().toEpochMilliseconds()
                val retained = snapshot.events.filter { it.ts in (now - RetentionMs)..(now + 60_000) }
                if (retained.size != snapshot.events.size) {
                    health.update { it.copy(queued = retained.size, dropped = it.dropped + snapshot.events.size - retained.size) }
                    snapshot = snapshot.copy(events = retained, inFlightIds = emptyList())
                }
                if (snapshot.events.isEmpty()) {
                    if (dirty || !health.value.durable) persist()
                    return@withLock emptyList()
                }
                if (snapshot.inFlightIds.isEmpty()) {
                    val first = snapshot.events.first()
                    val candidates = snapshot.events.take(batchSize)
                    val digest = candidates.firstNotNullOfOrNull { it.span?.graphDigest?.takeIf(String::isNotBlank) }
                    val events = candidates.takeWhile { it.userId == first.userId && it.environment == first.environment && it.anonymous?.id == first.anonymous?.id &&
                        (it.span?.graphDigest.isNullOrBlank() || it.span?.graphDigest == digest) }
                    snapshot = snapshot.copy(inFlightIds = events.map { it.id })
                }
                if (!persist()) return
                snapshot.events.take(snapshot.inFlightIds.size)
            }
            if (batch.isEmpty()) {
                runCatching { linkCurrentIdentity(account()) }.onFailure { if (it is CancellationException) throw it }
                return
            }
            val receipt = deliver(batch)
            if (receipt == null) {
                if (!attemptedDelivery) return
                health.update { it.copy(failedBatches = it.failedBatches + 1) }
                mutex.withLock { persist() }
                return
            }
            val acknowledged = mutex.withLock {
                if (snapshot.inFlightIds != batch.map { it.id }) return@withLock true
                val previous = snapshot
                snapshot = snapshot.copy(events = snapshot.events.drop(batch.size), inFlightIds = emptyList())
                if (persist()) {
                    health.update { it.copy(queued = snapshot.events.size, dropped = it.dropped + receipt.quarantined,
                        retryDeduplicationBlocks = receipt.retryDeduplicationBlocks.coerceIn(0, 100000)) }
                    true
                } else {
                    snapshot = previous
                    false
                }
            }
            if (!acknowledged) return
        }
    }

    private suspend fun persist(): Boolean = try {
        val current = health.value
        val referencedDefinitions = definitions.value.filter { graph ->
            snapshot.events.any { it.span?.graphDigest == graph.definitionDigest }
        }
        snapshot = snapshot.copy(
            dropped = current.dropped,
            failedBatches = current.failedBatches,
            persistenceFailures = current.persistenceFailures,
            graphDefinitions = referencedDefinitions,
        )
        store.save(snapshot)
        dirty = false
        unpersistedEvents = 0
        health.update { it.copy(durable = it.buffered == 0) }
        true
    } catch (failure: Throwable) {
        if (failure is CancellationException) throw failure
        health.update { it.copy(persistenceFailures = it.persistenceFailures + 1, durable = false) }
        false
    }

    private class Receipt(val retryDeduplicationBlocks: Int, val quarantined: Int = 0)

    private suspend fun deliver(events: List<AnalyticsEvent>): Receipt? {
        attemptedDelivery = false
        repeat(maxRetries) { attempt ->
            var admission: Triple<String?, String, Int>? = null
            try {
                val user = account()
                val identity = events.first().anonymous
                if (anonymousIngest != null && identity != null) {
                    attemptedDelivery = true
                    val request = AnonymousAnalyticsBatch(identity.id, identity.firstOpenMillis, events.map {
                        AnonymousAnalyticsEvent(it.id, it.name, it.ts, it.sessionId, it.screen, it.appVersion, it.platform?.takeIf { platform -> platform in setOf("android", "ios", "web", "jvm", "unknown") } ?: "unknown", it.props)
                    })
                    anonymousIngest.invoke(request)
                    if (events.any { it.id == identity.firstOpenEventId }) sessionContext.acknowledgeAnonymousFirstOpen(identity.id)
                    return Receipt(0)
                }
                if (events.first().userId != user?.id || events.first().environment != environment()) return null
                if (anonymousIngest != null && !linkCurrentIdentity(user)) return null
                val headers = user?.headers().orEmpty()
                admission = Triple(user?.id, environment(), headers.hashCode())
                if (blockedAdmission == admission && nowMillis() < (health.value.nextAttemptAtMillis ?: 0)) return null
                blockedAdmission = null
                health.update { it.copy(blockedReason = null, nextAttemptAtMillis = null) }
                val digest = events.firstNotNullOfOrNull { it.span?.graphDigest?.takeIf(String::isNotBlank) }
                val definition = definitions.value.firstOrNull { it.definitionDigest == digest && (environment() to it.definitionDigest) !in uploadedDefinitions }
                attemptedDelivery = true
                val accepted = withContext(CallMetadata(headers)) { ingest(EventBatch(events, definition)) }
                if (definition != null && accepted.graphDefinitionDigest == definition.definitionDigest)
                    uploadedDefinitions += events.first().environment to definition.definitionDigest
                return Receipt(accepted.retryDeduplicationBlocks)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                val status = when (failure) {
                    is CallFailure -> failure.status
                    is ResponseException -> failure.response.status.value
                    else -> null
                }
                events.first().anonymous?.takeIf { status in AnonymousRefused }?.let { identity ->
                    if (status in AnonymousClosed && events.any { it.id == identity.firstOpenEventId })
                        sessionContext.acknowledgeAnonymousFirstOpen(identity.id)
                    return Receipt(0, events.size)
                }
                if (admission != null && status in Malformed) return Receipt(0, events.size)
                if (admission != null && status != null && status in 400..499 && status != 408 && status != 429) {
                    reject(admission, status == 401 || status == 403)
                    return null
                }
            }
            if (attempt + 1 < maxRetries) delay(initialBackoffMs * (1L shl attempt))
        }
        return null
    }

    private fun reject(admission: Triple<String?, String, Int>, authentication: Boolean) {
        blockedAdmission = admission
        health.update { it.copy(blockedReason = if (authentication) "Analytics authentication rejected" else "Analytics batch rejected", nextAttemptAtMillis = nowMillis() + RejectionBackoffMs) }
    }

    private companion object {
        const val GRAPH_DEFINITIONS_KEY = "analytics_graph_definitions_v1"
        const val RetentionMs = 24 * 60 * 60 * 1000L
        const val MaxEventBytes = 2048
        const val MaximumGraphBytes = 524_288
        const val RejectionBackoffMs = 300_000L
        const val DefaultPersistDebounceMs = 2_500L
        const val DefaultBackoffMs = 1_000L
        const val PersistBatchThreshold = 25
        val Malformed = setOf(400, 413, 422)
        val Departures = setOf(AnalyticsEvents.SIGNED_OUT, AnalyticsEvents.ACCOUNT_DELETED)
        val AnonymousClosed = setOf(404, 410, 422)
        val AnonymousRefused = setOf(400, 409, 413) + AnonymousClosed

        fun defaultPersistDebounceMs(flushIntervalMs: Long, initialBackoffMs: Long): Long =
            if (flushIntervalMs >= DefaultPersistDebounceMs && initialBackoffMs >= DefaultBackoffMs) {
                DefaultPersistDebounceMs
            } else {
                0L
            }
    }
}

internal fun String.boundedIdentity(): String? = takeIf { it.length in 1..128 && Regex("[A-Za-z0-9._:/ -]+").matches(it) }

private fun Map<String, Any>.toJsonProps(properties: Set<String>): Map<String, JsonElement> = entries.filter { it.key in properties }.take(24).mapNotNull { (key, value) ->
    val encoded = when (value) {
        is String -> value.boundedIdentity()?.let(::JsonPrimitive)
        is Boolean -> JsonPrimitive(value)
        is Number -> value.toDouble().takeIf(Double::isFinite)?.let { JsonPrimitive(value) }
        else -> null
    }
    encoded?.let { key to it }
}.toMap()
