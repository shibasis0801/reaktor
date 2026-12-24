package dev.shibasis.reaktor.cloud.database.branches

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.cloud.database.safety.ConnectionBroker
import dev.shibasis.reaktor.cloud.database.safety.CopyOnWriteBranchScope
import dev.shibasis.reaktor.cloud.database.safety.EngineSafetyRegistry
import dev.shibasis.reaktor.cloud.database.safety.LeaseOperation
import dev.shibasis.reaktor.cloud.database.safety.LeaseRefused
import dev.shibasis.reaktor.cloud.database.safety.LeaseRequest
import dev.shibasis.reaktor.cloud.database.safety.StoreRef
import dev.shibasis.reaktor.cloud.database.safety.Use
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmission
import dev.shibasis.reaktor.cloud.database.safety.WritePlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** The source binding identifies the exact bounded read in the audit ledger without recording query text. */
class ForkRequest(
    val source: StoreRef,
    val branchId: String,
    val readDigest: String,
    val ttlMillis: Long = CopyOnWriteBranchScope.MAX_TTL_MILLIS,
)

/** Both grants must be live before reading the source and after masking, even for a slow snapshot. */
class Rehearsals(
    private val owner: CoroutineScope,
    private val broker: ConnectionBroker,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun fork(who: AuthContext, request: ForkRequest, read: suspend () -> Snapshot): RehearsalBranch {
        owner.ensureActive()
        val source = request.source
        require(source.branchId == null) { "Nested branches cannot extend a rehearsal" }
        val engine = EngineSafetyRegistry.forEngine(requireNotNull(source.engine))
        require(engine.supportsCopyOnWriteBranch) { "This engine does not support branches" }
        val scope = CopyOnWriteBranchScope.maskedAgentBranch(request.branchId, clock(), request.ttlMillis)
        val target = source.copy(branchId = scope.branchId)
        val operation = LeaseOperation("branch.fork", scope.branchId, "rehearsal", request.readDigest)
        val capture = LeaseRequest(who, source, Use.Read, operation)
        val create = LeaseRequest(who, target, Use.Plan, operation)
        val ttl = minOf(scope.ttlMillis, ConnectionBroker.DEFAULT_MAX_TTL_MILLIS)
        broker.open(create, ttl).use { branch ->
            broker.open(capture, ttl).use { live ->
                branch.requireActive(create)
                live.requireActive(capture)
                val rows = MaskedRows(read())
                try {
                    live.requireActive(capture)
                    branch.requireActive(create)
                    owner.ensureActive()
                    check(clock() in scope.createdAtEpochMillis..<scope.expiresAtEpochMillis)
                    val access = BranchAccess(who, target, scope, broker, clock)
                    return RehearsalBranch(owner, access, rows)
                } catch (failure: Throwable) {
                    rows.destroy()
                    throw failure
                }
            }
        }
    }
}

internal class BranchAccess(
    who: AuthContext,
    val target: StoreRef,
    val scope: CopyOnWriteBranchScope,
    private val broker: ConnectionBroker,
    val clock: () -> Long,
) {
    private val owner = who.identity()

    fun <T> authorize(who: AuthContext, use: Use, digest: String, block: () -> T): T {
        val operation = LeaseOperation("branch.${use.capabilityAction}", scope.branchId, "rehearsal", digest)
        val request = LeaseRequest(who, target, use, operation)
        val remaining = scope.expiresAtEpochMillis - clock()
        broker.open(request, minOf(remaining, ConnectionBroker.DEFAULT_MAX_TTL_MILLIS)).use { lease ->
            if (who.identity() != owner) {
                lease.revoke()
                throw LeaseRefused("branch_owner_changed")
            }
            lease.requireActive(request)
            return block()
        }
    }

    private fun AuthContext.identity() = copy(
        permissions = emptySet(),
        roles = emptySet(),
        scopes = emptySet(),
        claims = JsonObject(emptyMap()),
    )
}

/**
 * A bounded, in-memory row rehearsal. Its only live read is consumed at fork. The overlay has no writer or promotion
 * path. Applying the same intent to production requires a new plan, credentials and the normal presence decision.
 */
class RehearsalBranch internal constructor(
    owner: CoroutineScope,
    private val access: BranchAccess,
    private val rows: MaskedRows,
) : AutoCloseable {
    val scope: CopyOnWriteBranchScope get() = access.scope
    val target: StoreRef get() = access.target
    private val generation = UUID.randomUUID().toString()
    private val expiry = owner.launch {
        delay((scope.expiresAtEpochMillis - access.clock()).coerceIn(0L, scope.ttlMillis))
    }

    init {
        expiry.invokeOnCompletion { synchronized(this) { rows.destroy() } }
    }

    val destroyed: Boolean get() = synchronized(this) { !expiry.isActive && rows.empty }

    @Synchronized
    fun read(who: AuthContext): Map<Int, List<String?>> {
        requireLive()
        val digest = WriteAdmission.digestOf(generation)
        return access.authorize(who, Use.Read, digest) { rows.read().also { requireLive() } }
    }

    @Synchronized
    fun plan(who: AuthContext, change: RowChange): RowPlan {
        val now = requireLive()
        val replacement = rows.prepare(change)
        val payload = replacement?.joinToString(",") ?: "delete"
        val digest = WriteAdmission.digestOf("$generation/${change.row}/$payload/${UUID.randomUUID()}")
        return access.authorize(who, Use.Plan, digest) {
            val ttl = minOf(WritePlan.MAX_EXPIRY_MILLIS, scope.expiresAtEpochMillis - now)
            val plan = RowPlan(target, scope, change.row, now, now + ttl, digest)
            rows.stage(plan, replacement)
            requireLive()
            plan
        }
    }

    @Synchronized
    fun apply(who: AuthContext, plan: RowPlan) {
        requireLive()
        access.authorize(who, Use.Apply, plan.digest) {
            check(requireLive() in plan.createdAtEpochMillis..<plan.expiresAtEpochMillis) {
                "Rehearsal plan is outside its lifetime"
            }
            rows.commit(plan)
        }
    }

    private fun requireLive(): Long {
        val now = access.clock()
        if (!expiry.isActive || now !in scope.createdAtEpochMillis..<scope.expiresAtEpochMillis) {
            close()
            throw LeaseRefused("branch_retired")
        }
        return now
    }

    @Synchronized
    override fun close() {
        expiry.cancel()
        rows.destroy()
    }
}
