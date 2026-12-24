package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.core.ObjectStore
import dev.shibasis.reaktor.telemetry.Crashlytics
import dev.shibasis.reaktor.telemetry.vitals.AppPerformance
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import dev.shibasis.reaktor.io.network.ClientPlatform
import dev.shibasis.reaktor.service.ClientDescription
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.installClientDescription
import dev.shibasis.reaktor.service.contract.CallAttributes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.random.Random

private const val SessionGapMs = 30 * 60 * 1000L
private const val PERSIST_GAP_MS = 60 * 1000L
private const val SESSION_KEY = "analytics_session_v1"

@Serializable
@SerialName("reaktor.analytics.StoredSession")
internal data class StoredSession(
    val id: String,
    val lastActivityMs: Long,
    val userId: String? = null,
    val anonymous: AnonymousInstallIdentity? = null,
) {
    fun resumable(now: Long, user: String?): Boolean =
        now >= lastActivityMs && now - lastActivityMs <= SessionGapMs && (user == null || userId == null || userId == user)
}

open class ApplicationSession(
    private val storage: () -> ObjectStore,
    private val origins: () -> List<String>,
    private val persistence: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val lock = SynchronizedObject()

    private var sessionId: String? = null
    private var lastActivityMs: Long = 0L
    private var userId: String? = null
    private var route: String? = null
    private var diagnosticsIdentity: Map<String, String?> = emptyMap()
    private var propagationInstalled = false
    private var restored = false
    private var adopted: Pair<String, String>? = null
    private var anonymous: AnonymousInstallIdentity? = null
    private var adoptedAnonymous: Pair<String, AnonymousInstallIdentity>? = null
    private var persistedAt = 0L

    var appVersion: String? = null
    var platform: String? = null
    var geoCell: String? = null

    fun initializeDiagnostics(identity: Map<String, String?>) = synchronized(lock) {
        diagnosticsIdentity = identity
        if (!propagationInstalled) {
            CallAttributes.install { mapOf(ServiceCall.SessionAttribute to currentSessionId()) }
            installClientDescription(origins) { ClientDescription(platform.orEmpty(), appVersion.orEmpty(), ClientPlatform.os, ClientPlatform.device) }
            propagationInstalled = true
        }
        Feature.Crashlytics?.clearContext()
        publishDiagnostics()
    }

    fun setEnvironment(environment: String) = synchronized(lock) {
        diagnosticsIdentity = diagnosticsIdentity + ("reaktor.environment" to environment)
        publishDiagnostics()
    }

    fun touch(): String = touch(Clock.System.now().toEpochMilliseconds())

    internal fun touch(now: Long): String = synchronized(lock) {
        anonymousLocked(now)
        val current = sessionId
        val active = current?.takeUnless { now < lastActivityMs || now - lastActivityMs > SessionGapMs } ?: generateSessionId(now).also(::begin)
        lastActivityMs = now
        persistLocked(now, current != active)
        active
    }

    private fun begin(id: String) {
        sessionId = id
        route = null
        Feature.Crashlytics?.setContext(mapOf("reaktor.route" to null, "reaktor.trace_id" to null, "reaktor.span_id" to null, "reaktor.node" to null, "reaktor.graph_digest" to null))
        publishDiagnostics()
    }

    fun currentSessionId(): String = synchronized(lock) { sessionId ?: touch() }

    suspend fun restore() {
        restore { storage().state<StoredSession>(SESSION_KEY).get() }
    }

    internal suspend fun restore(state: suspend () -> StoredSession?) {
        val saved = runCatchingCancellable { state() }.getOrNull()
        val toPersist = synchronized(lock) {
            if (restored) return
            restored = true
            val now = Clock.System.now().toEpochMilliseconds()
            val current = sessionId
            val priorAnonymous = anonymous
            val storedAnonymous = saved?.anonymous?.takeIf { it.valid(now) &&
                (userId == null || it.linkedPerson == null || it.linkedPerson == userId) }
            if (storedAnonymous != null) {
                anonymous = storedAnonymous
                if (priorAnonymous != null && priorAnonymous.id != storedAnonymous.id)
                    adoptedAnonymous = priorAnonymous.id to storedAnonymous
            } else anonymousLocked(now)
            if (saved != null && saved.resumable(now, userId) && saved.id != current) {
                if (current != null) adopted = current to saved.id
                sessionId = saved.id
                publishDiagnostics()
            }
            if (sessionId == null) sessionId = generateSessionId(now)
            lastActivityMs = maxOf(lastActivityMs, now)
            persistedAt = now
            sessionId?.let { StoredSession(it, lastActivityMs, userId, anonymous) }
        }
        if (toPersist != null) {
            runCatchingCancellable { storage().state<StoredSession>(SESSION_KEY).set(toPersist) }
        }
    }

    internal fun canonical(session: String): String = synchronized(lock) {
        adopted?.takeIf { it.first == session }?.second ?: session
    }

    fun setPerson(person: String?) {
        setPersonLocked(person)
        if (person != null) AppPerformance.flush()
    }

    private fun setPersonLocked(person: String?) = synchronized(lock) {
        val next = person
        if (userId == next) return@synchronized
        val switched = userId != null && next != null
        val now = Clock.System.now().toEpochMilliseconds()
        val install = anonymousLocked(now)
        if (userId != null && userId != next || next != null && install.linkedPerson != null && install.linkedPerson != next) {
            anonymous = AnonymousInstallIdentity.create(now)
            adoptedAnonymous = null
        }
        userId = next
        if (switched) {
            val now = Clock.System.now().toEpochMilliseconds()
            sessionId = generateSessionId(now)
            lastActivityMs = now
            route = null
            Feature.Crashlytics?.clearContext()
        }
        publishDiagnostics()
        persistLocked(Clock.System.now().toEpochMilliseconds(), true)
    }

    fun currentUserId(): String? = synchronized(lock) { userId }

    internal fun <T> withAnalyticsIdentity(block: (String?, AnonymousInstallIdentity) -> T): T = synchronized(lock) {
        block(userId, anonymousLocked(Clock.System.now().toEpochMilliseconds()))
    }

    fun currentAnonymousIdentity(): AnonymousInstallIdentity = synchronized(lock) {
        anonymousLocked(Clock.System.now().toEpochMilliseconds())
    }

    internal fun canonicalAnonymous(id: String): AnonymousInstallIdentity? = synchronized(lock) {
        adoptedAnonymous?.takeIf { it.first == id }?.second
    }

    internal fun acknowledgeAnonymousFirstOpen(id: String) = synchronized(lock) {
        val current = anonymous ?: return@synchronized
        if (current.id != id) return@synchronized
        anonymous = current.copy(firstOpenAccepted = true)
        persistLocked(Clock.System.now().toEpochMilliseconds(), true)
    }

    internal fun acknowledgeAnonymousLink(id: String, person: String) = synchronized(lock) {
        val current = anonymous ?: return@synchronized
        if (current.id != id) return@synchronized
        require(current.linkedPerson == null || current.linkedPerson == person)
        anonymous = current.copy(linkedPerson = person)
        persistLocked(Clock.System.now().toEpochMilliseconds(), true)
    }

    private fun anonymousLocked(now: Long): AnonymousInstallIdentity =
        anonymous ?: AnonymousInstallIdentity.create(now).also { anonymous = it }

    fun currentRoute(): String? = synchronized(lock) { route }

    fun recordRoute(route: String) = synchronized(lock) {
        if (route.length in 1..64 && Regex("[A-Za-z0-9._:/ {}-]+").matches(route)) {
            this.route = route
            Feature.Crashlytics?.setContext(mapOf("reaktor.route" to route.filter { it != '{' && it != '}' }))
            Feature.Crashlytics?.log("route:$route")
        }
    }

    private fun persistLocked(now: Long, changed: Boolean) {
        if (!restored || !changed && now - persistedAt < PERSIST_GAP_MS) return
        persistedAt = now
        val snapshot = StoredSession(sessionId ?: return, lastActivityMs, userId, anonymous)
        persistence.launch { runCatching { storage().state<StoredSession>(SESSION_KEY).set(snapshot) } }
    }

    private fun publishDiagnostics() {
        Feature.Crashlytics?.let {
            it.setContext(diagnosticsIdentity + ("reaktor.application_session" to sessionId))
            it.setUserId(userId.orEmpty())
        }
    }

    private fun generateSessionId(nowMs: Long): String {
        val rand = Random.nextLong(0, Long.MAX_VALUE).toString(16)
        return "${nowMs.toString(16)}-$rand"
    }
}
