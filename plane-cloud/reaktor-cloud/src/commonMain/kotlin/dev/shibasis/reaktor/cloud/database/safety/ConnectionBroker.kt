@file:OptIn(ExperimentalAtomicApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDecision
import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.auth.kernel.LocalAuthorizer
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.ceiling
import dev.shibasis.reaktor.auth.kernel.permits
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.uuid.Uuid

@Serializable
enum class StoreEngine {
    Postgres,
    Memgraph,
    D1,
    ClickHouse,
    SQLite,
}

typealias DatabaseEngine = StoreEngine

/** Inspection adapters have no statement classifier or write authority. */
@Serializable
enum class InspectionProvider { Kv, R2, DurableObjects, PubSub }

@Serializable
enum class Use(val capabilityAction: String) {
    Read("read"),
    Plan("plan"),
    Apply("apply"),
    Admin("admin"),
}

@Serializable
data class StoreRef(
    val environment: String,
    val storeId: String,
    val engine: StoreEngine?,
    val branchId: String? = null,
    val inspection: InspectionProvider? = null,
) {
    init {
        require((engine == null) != (inspection == null)) { "Name exactly one store engine or inspection provider" }
        require(SegmentPattern.matches(environment)) { "Invalid environment segment: '$environment'" }
        require(SegmentPattern.matches(storeId)) { "Invalid storeId segment: '$storeId'" }
        if (branchId != null) {
            val normalized = branchId.removePrefix("branch:")
            require(SegmentPattern.matches(normalized)) { "Invalid branchId segment: '$branchId'" }
        }
    }

    val normalizedBranchSegment: String?
        get() = branchId?.let { if (it.startsWith("branch:")) it else "branch:$it" }

    val capabilityPath: String
        get() = buildString {
            append("env:").append(environment)
            append("/store:").append(storeId)
            normalizedBranchSegment?.let { append('/').append(it) }
        }

    fun requiredCapability(use: Use): String = "data:${use.capabilityAction}@$capabilityPath"

    companion object {
        private val SegmentPattern = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$""")
    }
}

@Serializable
data class ConnectionLease(
    val leaseId: String,
    val principalId: String,
    val principalKind: PrincipalKind,
    val store: StoreRef,
    val use: Use,
    val requiredCapability: String,
    val issuedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val readOnlyEnforced: Boolean,
    val sessionSettings: Map<String, String> = emptyMap(),
) {
    /** Copies and wire round trips are evidence only. Only the broker activates the original instance. */
    @Transient
    private val issued = AtomicBoolean(false)

    internal fun activate() = issued.store(true)

    internal fun retire() = issued.store(false)

    fun isActive(nowMillis: Long): Boolean =
        issued.load() && nowMillis in issuedAtEpochMillis..<expiresAtEpochMillis
}

@Serializable
data class BrokerAuditEntry(
    val sequence: Long,
    val timestampMillis: Long,
    val principalId: String?,
    val principalKind: PrincipalKind?,
    val store: StoreRef,
    val use: Use,
    val requiredCapability: String,
    val allowed: Boolean,
    val reason: String,
    val leaseId: String? = null,
    val ttlMillis: Long,
    val operation: LeaseOperation? = null,
)

interface BrokerAuditLedger {
    fun append(entry: BrokerAuditEntry)
    fun entries(): List<BrokerAuditEntry>
}

class MemoryBrokerAuditLedger(private val capacity: Int = Int.MAX_VALUE) : BrokerAuditLedger {
    private val rows = AtomicReference<List<BrokerAuditEntry>>(emptyList())

    init {
        require(capacity > 0)
    }

    override fun append(entry: BrokerAuditEntry) {
        while (true) {
            val current = rows.load()
            if (rows.compareAndSet(current, (current + entry).takeLast(capacity))) return
        }
    }

    override fun entries(): List<BrokerAuditEntry> = rows.load().sortedBy { it.sequence }
}

sealed interface LeaseOutcome {
    val auditEntry: BrokerAuditEntry

    data class Granted(
        val lease: ConnectionLease,
        override val auditEntry: BrokerAuditEntry,
    ) : LeaseOutcome

    data class Denied(
        val statusCode: Int,
        val reason: String,
        override val auditEntry: BrokerAuditEntry,
    ) : LeaseOutcome
}

/**
 * Capability-gated database connection broker enforcing path capabilities
 * `data:<use>@env:<e>/store:<id>` under the credential ceiling, ClickHouse view-only agent
 * restrictions, and immutable audit ledger recording on every grant or refusal.
 */
class ConnectionBroker(
    val ledger: BrokerAuditLedger = MemoryBrokerAuditLedger(),
    private val maxTtlMillis: Long = DEFAULT_MAX_TTL_MILLIS,
    private val allowDelegatedActors: Boolean = false,
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val sequence = AtomicLong(0L)

    /** Only the live scope can authorize credential access. Serialized lease metadata cannot reopen it. */
    fun open(request: LeaseRequest, ttlMillis: Long): ConnectionScope {
        requireNotNull(request.operation) { "A scoped lease needs an audited operation" }
        val result = issue(request, ttlMillis)
        if (result is LeaseOutcome.Denied) throw LeaseRefused(result.reason)
        val granted = result as LeaseOutcome.Granted
        return ConnectionScope(request, granted.lease, clockMillis) { reason ->
            ledger.append(
                granted.auditEntry.copy(
                    sequence = sequence.addAndFetch(1L),
                    timestampMillis = clockMillis(),
                    allowed = reason == "released",
                    reason = reason,
                ),
            )
        }
    }

    fun lease(
        who: AuthContext?,
        ref: StoreRef,
        use: Use,
        ttlMillis: Long,
    ): LeaseOutcome = issue(LeaseRequest(who, ref, use), ttlMillis)

    private fun issue(request: LeaseRequest, ttlMillis: Long): LeaseOutcome {
        val now = clockMillis()
        val who = request.who
        val capability = request.store.requiredCapability(request.use)
        fun refuse(status: Int, reason: String) = deny(request, ttlMillis, now, status, reason)
        if (ttlMillis !in 1L..maxTtlMillis || now > Long.MAX_VALUE - ttlMillis) {
            return refuse(400, "ttl_out_of_bounds")
        }
        if (who == null || who.principal.id.isBlank()) return refuse(401, "missing_auth_context")
        if (request.store.inspection != null && request.use != Use.Read) {
            return refuse(403, "inspection_read_only")
        }
        if (request.store.engine == StoreEngine.ClickHouse &&
            who.principal.kind == PrincipalKind.AGENT && request.use != Use.Read
        ) {
            return refuse(403, "clickhouse_agent_readonly_only")
        }
        val decision = LocalAuthorizer.authorize(who, buildRequirement(capability))
        if (decision is AuthDecision.Deny) return refuse(decision.statusCode, decision.reason.name.lowercase())
        if (who.ceiling?.covers(capability) == false) return refuse(403, "credential_ceiling")
        return grant(request, ttlMillis, now)
    }

    private fun buildRequirement(requiredCapability: String): AuthRequirement {
        val base = permits(requiredCapability).forKinds(
            PrincipalKind.USER,
            PrincipalKind.SERVICE,
            PrincipalKind.AGENT,
            PrincipalKind.DEVICE,
        )
        return if (allowDelegatedActors) base.allowDelegatedActor() else base
    }

    private fun grant(request: LeaseRequest, ttlMillis: Long, nowMillis: Long): LeaseOutcome.Granted {
        val who = requireNotNull(request.who)
        val ref = request.store
        val use = request.use
        val requiredCapability = ref.requiredCapability(use)
        val seq = sequence.addAndFetch(1L)
        val provider = ref.engine?.name ?: requireNotNull(ref.inspection).name
        val leaseId = "lease-${provider.lowercase()}-${Uuid.random()}"
        val readOnly = use == Use.Read || use == Use.Plan
        val lease = ConnectionLease(
            leaseId = leaseId,
            principalId = who.principal.id,
            principalKind = who.principal.kind,
            store = ref,
            use = use,
            requiredCapability = requiredCapability,
            issuedAtEpochMillis = nowMillis,
            expiresAtEpochMillis = nowMillis + ttlMillis,
            readOnlyEnforced = readOnly,
            sessionSettings = ref.engine?.let { engineSessionSettings(it, use, who.principal.kind) }.orEmpty(),
        )
        val audit = BrokerAuditEntry(
            sequence = seq,
            timestampMillis = nowMillis,
            principalId = who.principal.id,
            principalKind = who.principal.kind,
            store = ref,
            use = use,
            requiredCapability = requiredCapability,
            allowed = true,
            reason = "granted",
            leaseId = leaseId,
            ttlMillis = ttlMillis,
            operation = request.operation,
        )
        ledger.append(audit)
        lease.activate()
        return LeaseOutcome.Granted(lease, audit)
    }

    private fun deny(
        request: LeaseRequest,
        ttlMillis: Long,
        nowMillis: Long,
        statusCode: Int,
        reason: String,
    ): LeaseOutcome.Denied {
        val audit = BrokerAuditEntry(
            sequence = sequence.addAndFetch(1L),
            timestampMillis = nowMillis,
            principalId = request.who?.principal?.id,
            principalKind = request.who?.principal?.kind,
            store = request.store,
            use = request.use,
            requiredCapability = request.store.requiredCapability(request.use),
            allowed = false,
            reason = reason,
            leaseId = null,
            ttlMillis = ttlMillis,
            operation = request.operation,
        )
        ledger.append(audit)
        return LeaseOutcome.Denied(statusCode, reason, audit)
    }

    private fun engineSessionSettings(
        engine: StoreEngine,
        use: Use,
        kind: PrincipalKind,
    ): Map<String, String> = when (engine) {
        StoreEngine.ClickHouse -> clickHouseSessionSettings(use, kind)
        StoreEngine.Postgres -> postgresSessionSettings(use)
        StoreEngine.SQLite -> sqliteSessionSettings(use)
        StoreEngine.D1 -> mapOf("d1_mode" to use.capabilityAction)
        StoreEngine.Memgraph -> mapOf("access_mode" to if (use == Use.Read || use == Use.Plan) "READ" else "WRITE")
    }

    private fun clickHouseSessionSettings(use: Use, kind: PrincipalKind): Map<String, String> =
        if (use == Use.Read || use == Use.Plan || kind == PrincipalKind.AGENT) mapOf("readonly" to "1") else emptyMap()

    private fun postgresSessionSettings(use: Use): Map<String, String> =
        if (use == Use.Read || use == Use.Plan) {
            mapOf("default_transaction_read_only" to "on", "lock_timeout" to "5s")
        } else {
            mapOf("lock_timeout" to "5s", "statement_timeout" to "30s")
        }

    private fun sqliteSessionSettings(use: Use): Map<String, String> =
        if (use == Use.Read || use == Use.Plan) {
            mapOf("query_only" to "ON", "busy_timeout" to "5000")
        } else {
            mapOf("busy_timeout" to "5000", "foreign_keys" to "ON")
        }

    companion object {
        const val DEFAULT_MAX_TTL_MILLIS: Long = 15L * 60L * 1000L
    }
}
