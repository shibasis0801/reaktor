package dev.shibasis.reaktor.auth.services

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

data class RetentionSweepReport(
    val refreshTokens: Int,
    val sessions: Int,
    val auditEvents: Int,
    val dryRun: Boolean,
)

class AuthRetentionReaper(
    private val openConnection: () -> Connection,
    private val policy: Policy = Policy(),
    private val clock: Clock = Clock.System,
) {
    data class Policy(
        val refreshRetention: Duration = 30.days,
        val sessionRetention: Duration = 30.days,
        val auditRetention: Duration = 90.days,
        val batchSize: Int = 1000,
        val dryRun: Boolean = true,
    ) {
        init {
            require(listOf(refreshRetention, sessionRetention, auditRetention).all { it.isFinite() && it.isPositive() })
            require(batchSize > 0)
        }
    }

    suspend fun sweep(): RetentionSweepReport = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val now = clock.now()
        openConnection().use { db ->
            if (db.transactionIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                db.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            }
            db.isReadOnly = policy.dryRun
            db.autoCommit = false
            try {
                context.ensureActive()
                val refreshTokens = sweep(db, Target.RefreshTokens, (now - policy.refreshRetention).toJavaInstant().atOffset(ZoneOffset.UTC))
                context.ensureActive()
                val sessions = sweep(db, Target.Sessions, (now - policy.sessionRetention).toJavaInstant().atOffset(ZoneOffset.UTC))
                context.ensureActive()
                val auditEvents = sweep(db, Target.AuditEvents, (now - policy.auditRetention).toJavaInstant().atOffset(ZoneOffset.UTC))
                context.ensureActive()
                db.commit()
                RetentionSweepReport(refreshTokens, sessions, auditEvents, policy.dryRun)
            } catch (failure: Throwable) {
                runCatching { db.rollback() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun sweep(db: Connection, target: Target, cutoff: OffsetDateTime): Int {
        if (policy.dryRun) {
            return db.prepareStatement("SELECT COUNT(*) ${target.eligible}").use { statement ->
                target.bindCutoff(statement, cutoff)
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    Math.toIntExact(rows.getLong(1))
                }
            }
        }

        val selected = db.prepareStatement(
            "SELECT target_row.id ${target.eligible} ORDER BY target_row.${target.orderColumn}, target_row.id LIMIT ? FOR UPDATE SKIP LOCKED"
        ).use { statement ->
            val limitParameter = target.bindCutoff(statement, cutoff)
            statement.setInt(limitParameter, policy.batchSize)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getObject(1, UUID::class.java))
                }
            }
        }
        if (selected.isEmpty()) return 0

        val ids = db.createArrayOf("uuid", selected.toTypedArray())
        try {
            return db.prepareStatement("DELETE ${target.eligible} AND target_row.id = ANY (?)").use { statement ->
                val idParameter = target.bindCutoff(statement, cutoff)
                statement.setArray(idParameter, ids)
                statement.executeUpdate()
            }
        } finally {
            ids.free()
        }
    }

    private enum class Target(
        relation: String,
        val orderColumn: String,
        predicate: String,
        private val cutoffCount: Int = 1,
    ) {
        RefreshTokens(
            "refresh_token",
            "expires_at",
            "(target_row.revoked_at IS NOT NULL AND target_row.revoked_at < ?) OR target_row.expires_at < ?",
            cutoffCount = 2,
        ),
        Sessions(
            "session",
            "expires_at",
            """
            target_row.expires_at < ?
            AND NOT EXISTS (SELECT 1 FROM heimdall.refresh_token token WHERE token.session_id = target_row.id)
            AND NOT EXISTS (SELECT 1 FROM heimdall.auth_audit_event audit WHERE audit.session_id = target_row.id)
            """.trimIndent(),
        ),
        AuditEvents("auth_audit_event", "created_at", "target_row.created_at < ?");

        val eligible = "FROM heimdall.$relation AS target_row WHERE ($predicate)"

        fun bindCutoff(statement: PreparedStatement, cutoff: OffsetDateTime): Int {
            statement.queryTimeout = 10
            for (index in 1..cutoffCount) statement.setObject(index, cutoff)
            return cutoffCount + 1
        }
    }
}
