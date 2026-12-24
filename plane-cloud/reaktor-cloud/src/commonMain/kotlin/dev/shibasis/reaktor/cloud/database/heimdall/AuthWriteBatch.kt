package dev.shibasis.reaktor.cloud.database.heimdall

import dev.shibasis.reaktor.cloud.database.TypedWrite
import dev.shibasis.reaktor.cloud.database.safety.WriteAuthority

/**
 * One reviewed change to heimdall: the writes that make it and the audit rows that record it, applied in one
 * transaction. A change without an audit row, or audit rows without a change, cannot be built, so heimdall never
 * changes without a trace and the trail never grows on its own.
 */
class AuthWriteBatch(val summary: String, val writes: List<AuthWrite>, val audit: List<AuditRow>) {
    init {
        require(summary.isNotBlank()) { "A change says what it does" }
        require(writes.isNotEmpty()) { "A change writes at least one heimdall row" }
        require(audit.isNotEmpty()) { "A change leaves at least one audit row" }
    }

    /** Every authority this change needs, each named once. */
    val authorities: Set<String> get() = writes.mapTo(LinkedHashSet()) { it.kind.authority }

    val typed: TypedWrite get() = TypedWrite(writes.map { it.statement } + audit.map { it.statement })

    companion object {
        /** Reviewed changes applied together, in order, as one typed write. */
        fun typed(changes: List<AuthWriteBatch>): TypedWrite = TypedWrite(changes.flatMap { it.typed.statements })

        fun authorities(changes: List<AuthWriteBatch>): Set<String> =
            changes.flatMapTo(LinkedHashSet()) { it.authorities }
    }
}

/**
 * The authorities heimdall changes need, one per kind of change. In production [WriteAuthority] admits a change only
 * for a caller who holds every authority its writes name.
 */
object AuthWriteAuthority {
    const val ROLES = "auth:roles:write"
    const val GRANTS = "auth:grants:write"
    const val SESSIONS = "auth:sessions:revoke"
    const val TOKENS = "auth:tokens:revoke"
    const val MINT = "auth:pat:mint"
    const val SECRETS = "auth:service-accounts:rotate"
}
