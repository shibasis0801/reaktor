package dev.shibasis.reaktor.cloud.database.heimdall

import dev.shibasis.reaktor.auth.AuthAuditEventType
import dev.shibasis.reaktor.auth.AuthAuditOutcome
import dev.shibasis.reaktor.auth.AuthCredentialType
import dev.shibasis.reaktor.auth.AuthGrantType
import dev.shibasis.reaktor.cloud.database.Bind
import dev.shibasis.reaktor.cloud.database.BoundQueryParameter
import dev.shibasis.reaktor.cloud.database.TypedStatement
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Every heimdall write Reaktor tooling produces: the one table it changes and the authority it needs. */
@Serializable
enum class AuthWriteKind(val table: String, val authority: String) {
    CreateRole("role", AuthWriteAuthority.ROLES),
    UpdateRole("role", AuthWriteAuthority.ROLES),
    DeleteRole("role", AuthWriteAuthority.ROLES),
    CreatePermission("permission", AuthWriteAuthority.ROLES),
    DeletePermission("permission", AuthWriteAuthority.ROLES),
    LinkPermission("role_permissions", AuthWriteAuthority.ROLES),
    UnlinkPermission("role_permissions", AuthWriteAuthority.ROLES),
    AssignRole("principal_role", AuthWriteAuthority.GRANTS),
    RevokeRole("principal_role", AuthWriteAuthority.GRANTS),
    RevokeRefresh("refresh_token", AuthWriteAuthority.SESSIONS),
    EndSession("session", AuthWriteAuthority.SESSIONS),
    MintToken("personal_access_token", AuthWriteAuthority.MINT),
    RevokeToken("personal_access_token", AuthWriteAuthority.TOKENS),
    RotateSecret("service_account", AuthWriteAuthority.SECRETS),
}

/**
 * One heimdall statement built for the producer its [kind] names. Only the catalogs build them, so every value a
 * heimdall write carries travels as a typed parameter.
 */
class AuthWrite internal constructor(val kind: AuthWriteKind, val statement: TypedStatement) {
    internal companion object {
        fun of(kind: AuthWriteKind, sql: String, vararg values: BoundQueryParameter) =
            AuthWrite(kind, TypedStatement(sql, values.toList()))

        fun inserting(kind: AuthWriteKind, values: List<Pair<String, BoundQueryParameter>>) =
            AuthWrite(kind, insertInto(kind.table, values))
    }
}

/** One audit row. The trail only grows, so no other statement reaches its table. */
class AuditRow internal constructor(val statement: TypedStatement) {
    companion object {
        private const val REASON_CHARS = 500
        private const val REQUEST_CHARS = 120

        /** The row that records [entry]; its reason and request id are trimmed to their column limits. */
        fun of(entry: AuditEntry): AuditRow {
            val values =
                listOfNotNull(
                    "id" to Bind.uuid(entry.id),
                    "event_type" to Bind.text(entry.type.name),
                    "outcome" to Bind.text(AuthAuditOutcome.SUCCESS.name),
                    entry.subject?.let { "subject_principal_id" to Bind.uuid(it) },
                    entry.app?.let { "app_id" to Bind.uuid(it) },
                    entry.tenant?.let { "tenant_id" to Bind.uuid(it) },
                    entry.context?.let { "context_id" to Bind.uuid(it) },
                    entry.session?.let { "session_id" to Bind.uuid(it) },
                    entry.token?.let { "token_id" to Bind.text(it) },
                    entry.credential?.let { "credential_type" to Bind.text(it.wireName) },
                    entry.grant?.let { "grant_type" to Bind.text(it.wireName) },
                    entry.audience?.let { "audience" to Bind.text(it) },
                    "scopes" to Bind.json(jsonNames(entry.scopes)),
                    entry.reason?.let { "reason" to Bind.text(it.take(REASON_CHARS)) },
                    entry.request?.let { "request_id" to Bind.text(it.take(REQUEST_CHARS)) },
                    "user_agent" to Bind.text(entry.userAgent),
                    emptyData,
                )
            return AuditRow(insertInto("auth_audit_event", values))
        }
    }
}

/** What an audit row records about one change. */
data class AuditEntry(
    val id: String,
    val type: AuthAuditEventType,
    val app: String?,
    val userAgent: String,
    val reason: String? = null,
    val subject: String? = null,
    val tenant: String? = null,
    val context: String? = null,
    val session: String? = null,
    val token: String? = null,
    val credential: AuthCredentialType? = null,
    val grant: AuthGrantType? = null,
    val audience: String? = null,
    val scopes: List<String> = emptyList(),
    val request: String? = null,
)

/** A personal access token as heimdall stores it: the hash of the secret, never the secret. */
data class TokenRecord(
    val id: String,
    val principal: String,
    val app: String,
    val name: String,
    val hash: String,
    val scopes: List<String>,
    val audiences: List<String>,
    val expiresAt: String?,
    val data: String,
) {
    override fun toString(): String = "TokenRecord($id, $name, hash redacted)"
}

/** Every heimdall row carries `data`; inserts name it rather than lean on a default only some schemas declare. */
internal val emptyData = "data" to Bind.json("{}")

internal fun insertInto(table: String, values: List<Pair<String, BoundQueryParameter>>): TypedStatement {
    val columns = values.joinToString { it.first }
    val marks = values.joinToString { "?" }
    return TypedStatement("INSERT INTO heimdall.$table ($columns) VALUES ($marks)", values.map { it.second })
}

internal fun jsonNames(values: List<String>): String =
    JsonArray(values.distinct().sorted().map(::JsonPrimitive)).toString()
