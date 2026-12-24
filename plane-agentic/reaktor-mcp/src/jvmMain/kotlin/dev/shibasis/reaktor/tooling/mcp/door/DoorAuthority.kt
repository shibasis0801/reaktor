package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.code.planFingerprint
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.ToolingCall
import dev.shibasis.reaktor.tooling.mcp.output.Disclosure
import dev.shibasis.reaktor.tooling.narrowedBy
import dev.shibasis.reaktor.tooling.operation.Access
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * What each seat may cause through a provider that does not govern itself.
 *
 * Reaktor's own servers keep their own gates: the workspace has entitlements and preconditions,
 * the kernel and desktop are read-only by construction and route every write through a reviewed
 * plan. This is for everything else, where nothing stands between an agent and a vendor's API.
 */
@Serializable
data class DoorPolicy(
    /** Keyed by seat; `*` is every seat without an entry of its own. */
    val seats: Map<String, SeatPolicy> = emptyMap(),
    val approvalMinutes: Long = 15,
    val maxResultChars: Int = 400_000,
    /** Put the question in front of a person as a dialog, where the host can. A terminal always works too. */
    val approvalDialog: Boolean = true,
) {
    fun seat(name: String?): SeatPolicy {
        if (name.isNullOrBlank() || name == "*" || name == "unresolved") return SeatPolicy.ReadOnly
        val configured = seats[name] ?: seats["*"]
        return when (PrincipalPolicy.mode(name)) {
            SeatMode.FullAccess -> configured ?: SeatPolicy(mode = SeatMode.FullAccess)
            SeatMode.Guarded -> configured?.let { SeatPolicy.Public.narrowedBy(it) } ?: SeatPolicy.Public
            else -> seats[name] ?: SeatPolicy.ReadOnly
        }
    }

    companion object {
        const val PATH = ".reaktor/mcp-policy.json"
        val Guarded = DoorPolicy(mapOf("*" to SeatPolicy.Guarded))

        /**
         * The machine's policy and the workspace's, and for each seat the stricter of the two.
         * A workspace file is one an agent can edit, so it can only ever narrow what the machine allows.
         */
        fun load(workspace: File, home: File = File(System.getProperty("user.home"))): DoorPolicy {
            val machine = read(File(home, PATH)) ?: DoorPolicy()
            val project = read(File(workspace, PATH)) ?: return machine
            val names = machine.seats.keys + project.seats.keys + PrincipalPolicy.local + PrincipalPolicy.guarded
            val seats = (names - "*").associateWith { name ->
                val constraint = project.seats[name] ?: project.seats["*"]
                val granted = machine.seat(name)
                if (constraint == null) granted else granted.narrowedBy(constraint)
            }
            return DoorPolicy(
                seats,
                minOf(machine.approvalMinutes, project.approvalMinutes),
                minOf(machine.maxResultChars, project.maxResultChars),
                machine.approvalDialog,
            )
        }

        /** Larger than any real policy; one this size is refused rather than silently replaced by the defaults. */
        const val MAX_BYTES = 64L * 1024

        /**
         * Absent means no policy. A policy that exists but cannot be read as one fails closed: a machine file
         * that narrows seats must never be skipped in favor of full access.
         */
        private fun read(file: File): DoorPolicy? {
            if (!file.exists()) return null
            check(file.isFile) { "${file.path} is not a regular file; refusing to run without this policy" }
            check(file.length() <= MAX_BYTES) {
                "${file.path} is larger than $MAX_BYTES bytes; refusing to run without this policy"
            }
            val text = file.readBytes().also { bytes ->
                check(bytes.size <= MAX_BYTES) { "${file.path} grew past $MAX_BYTES bytes while being read" }
            }.decodeToString()
            return DoorJson.decodeFromString(serializer(), text)
        }
    }
}

@Serializable
data class SeatPolicy(
    /** The highest effect this seat may cause without anyone being asked. */
    val allow: SafetyClass = SafetyClass.UnknownRemoteEffect,
    /** Above [allow] and up to here a person is asked first; above it the call is refused. */
    val ask: SafetyClass = SafetyClass.UnknownRemoteEffect,
    val plans: Boolean = false,
    val superadmin: Boolean = false,
    val mode: SeatMode? = null,
) {
    internal fun operationPolicy(): OperationSeatPolicy {
        val hasCustomCeilings = allow != SafetyClass.UnknownRemoteEffect || ask != SafetyClass.UnknownRemoteEffect
        val selected = when {
            hasCustomCeilings && mode == SeatMode.FullAccess -> SeatMode.OrganizationPolicy
            mode != null -> mode
            superadmin && !hasCustomCeilings -> SeatMode.FullAccess
            else -> SeatMode.OrganizationPolicy
        }
        val useGuardedDefaults = selected == SeatMode.Guarded && !hasCustomCeilings
        if (selected == SeatMode.FullAccess || selected == SeatMode.ReadOnly || useGuardedDefaults) {
            return OperationSeatPolicy(selected)
        }
        return OperationSeatPolicy(selected, allow, ask)
    }

    internal fun narrowedBy(other: SeatPolicy): SeatPolicy {
        val ours = operationPolicy()
        val theirs = other.operationPolicy()
        val mode = when {
            this.mode == SeatMode.ReadOnly || other.mode == SeatMode.ReadOnly -> SeatMode.ReadOnly
            this.mode == other.mode -> this.mode
            this.mode == SeatMode.Guarded || other.mode == SeatMode.Guarded -> SeatMode.Guarded
            else -> SeatMode.OrganizationPolicy
        }
        val allowPlans = (plans || ours.mode == SeatMode.FullAccess) && (other.plans || theirs.mode == SeatMode.FullAccess)
        return SeatPolicy(
            ours.allow.narrowedBy(theirs.allow), ours.ask.narrowedBy(theirs.ask),
            allowPlans, superadmin && other.superadmin, mode,
        )
    }

    companion object {
        val Guarded = SeatPolicy(plans = true, mode = SeatMode.Guarded)
        val Public = SeatPolicy(mode = SeatMode.Guarded)
        val ReadOnly = SeatPolicy(mode = SeatMode.ReadOnly)
    }
}

sealed interface DoorDecision {
    data object Allowed : DoorDecision
    data class Ask(val effect: SafetyClass) : DoorDecision
    data class Refused(val effect: SafetyClass, val reason: String) : DoorDecision
}

object DoorAuthority {
    /**
     * A provider's own word that a call only reads can lower its class to a live read, and only
     * where the provider list says that vendor is to be believed. Nothing a provider says can raise
     * what a seat is allowed.
     */
    fun effect(
        call: ToolingCall,
        provider: SafetyClass,
        overrides: Map<String, SafetyClass>,
        trustReadOnlyHint: Boolean,
    ): SafetyClass {
        overrides[call.name]?.let { return it }
        val trustedRead = trustReadOnlyHint && call.claims.readOnly == true
        return if (trustedRead && provider.covers(SafetyClass.LiveRead)) SafetyClass.LiveRead else provider
    }

    /**
     * True only when the statement can be shown to read and nothing else. Everything doubtful is a
     * write: one statement, a reading verb first, and none of the words that change, lock, wait or
     * reach outside the database anywhere in it, comments and string contents set aside.
     */
    fun readsOnly(sql: String): Boolean {
        val bare = sql.replace(Regex("--[^\n]*"), " ").replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("'(?:[^']|'')*'"), "''").replace(Regex("\\$([A-Za-z_]*)\\$[\\s\\S]*?\\$\\1\\$"), "''").trim().trimEnd(';').trim()
        if (bare.isEmpty() || bare.contains(';')) return false
        val words = Regex("[A-Za-z_][A-Za-z0-9_]*").findAll(bare.lowercase()).map { it.value }.toList()
        return words.firstOrNull() in READING_VERBS && words.none { it in CHANGING_WORDS }
    }

    private val READING_VERBS = setOf("select", "with", "show", "explain", "values", "table", "describe", "desc")
    private val CHANGING_WORDS = setOf("insert", "update", "delete", "merge", "upsert", "replace", "drop", "alter", "create", "truncate", "rename", "grant", "revoke",
        "copy", "call", "do", "execute", "prepare", "vacuum", "analyze", "reindex", "cluster", "refresh", "lock", "set", "reset", "begin", "start", "commit", "rollback",
        "savepoint", "into", "nextval", "setval", "pg_sleep", "dblink", "dblink_exec", "lo_import", "lo_export", "pg_read_file", "pg_read_binary_file", "pg_write_file",
        "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf", "attach", "detach", "optimize", "kill", "system", "load", "listen", "notify", "unlisten", "discard",
        "comment", "security", "reassign", "import", "export", "outfile", "dumpfile")

    fun decide(effect: SafetyClass, seat: SeatPolicy, ownPlan: Boolean = false): DoorDecision =
        when (seat.operationPolicy().access(effect)) {
            Access.Allowed -> DoorDecision.Allowed

            Access.Ask -> {
                if (ownPlan && seat.plans && SafetyClass.SourceWrite.covers(effect)) {
                    DoorDecision.Allowed
                } else {
                    DoorDecision.Ask(effect)
                }
            }

            Access.Refused -> DoorDecision.Refused(effect, "this seat may not cause ${effect.name}")
        }

    /** The exact call: who, what, and every argument in a fixed order. An approval is for this and nothing near it. */
    fun fingerprint(seat: String?, provider: String, call: String, arguments: JsonObject): String =
        planFingerprint(listOf(seat.orEmpty(), provider, call, canonical(arguments)))

    private fun canonical(value: JsonElement): String = when (value) {
        is JsonObject -> value.entries.sortedBy { it.key }.joinToString(",", "{", "}") { "${JsonPrimitive(it.key)}:${canonical(it.value)}" }
        is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
        else -> value.toString()
    }
}

/**
 * What may come back. A vendor's log line or a database row can carry a credential nobody meant
 * to show an agent, and an answer of any size goes into a model's context.
 */
object ResultGate {
    private val SECRETS = listOf(
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
        Regex("\\bgh[pousr]_[A-Za-z0-9]{36,}\\b"), Regex("\\bgithub_pat_[A-Za-z0-9_]{40,}\\b"),
        Regex("\\bsk-[A-Za-z0-9_-]{24,}\\b"), Regex("\\bAKIA[0-9A-Z]{16}\\b"), Regex("\\bxox[baprs]-[A-Za-z0-9-]{20,}\\b"),
        Regex("\\bsbp_[a-f0-9]{40}\\b"), Regex("\\bya29\\.[A-Za-z0-9_-]{40,}"),
        Regex("\\beyJ[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}\\b"),
        Regex("(?i)\\b(bearer)\\s+[A-Za-z0-9._~+/-]{32,}=*"),
    )

    private val assignments = Regex(
        """(?i)\b(?:bearer|basic)\s+[\w.~+/-]+=*|\b(?:password|api[_-]?key|token|secret)\s*[=:]\s*[^\s,;]+""",
    )

    private val embeddedSecret = Regex(
        """(?i)"(?:passw(?:or)?d|api[_-]?key|(?:(?:access|session|refresh|id)[_-]?)?token|""" +
            """(?:client[_-]?)?secret|authorization|cookie|credentials?|private[_-]?key)"\s*:\s*""",
    )

    private val embeddedClassification = Regex(
        """(?i)"(?:classification|sensitivity|data[_-]?class)"\s*:\s*""" +
            """"(?:private|restricted|credentials?|sensitive|pii|secret)"|"sensitive"\s*:\s*"?true""",
    )

    fun containsCredential(text: String): Boolean =
        assignments.containsMatchIn(text) || embeddedSecret.containsMatchIn(text) ||
            SECRETS.any { it.containsMatchIn(text) }

    /** Redact before clipping. Otherwise the visible prefix can evade a whole-credential pattern. */
    fun text(value: String, bytes: Int = 4096): String {
        val safe = if (value.trimStart().firstOrNull() in listOf('{', '[')) {
            val projected = apply(JsonObject(mapOf("message" to JsonPrimitive(value))), 1024 * 1024)
            (projected.result["message"] as? JsonPrimitive)?.content ?: "[withheld]"
        } else {
            clean(value) {}
        }
        val encoded = safe.encodeToByteArray()
        if (encoded.size <= bytes) return safe
        val prefix = encoded.copyOf(bytes.coerceAtLeast(0)).decodeToString()
        return prefix.trimEnd('\uFFFD')
    }

    internal fun clean(text: String, redacted: () -> Unit): String {
        if (embeddedSecret.containsMatchIn(text) || embeddedClassification.containsMatchIn(text)) {
            redacted()
            return "[withheld]"
        }
        var value = text
        for (pattern in SECRETS + assignments) {
            value = pattern.replace(value) {
                redacted()
                "[withheld]"
            }
        }
        return value
    }

    class Gated(val result: JsonObject, val redactions: Int, val truncated: Boolean)

    /** The legacy setting now caps encoded UTF-8 bytes, including keys, escapes and container punctuation. */
    fun apply(result: JsonObject, maxChars: Int): Gated = Disclosure(maxChars).filter(result)

    /** Preserve protocol correlation even if a provider's entire payload has to be withheld. */
    fun rpc(message: JsonElement, bytes: Int = 16 * 1024 * 1024): JsonElement {
        if (message !is JsonObject) {
            return apply(JsonObject(mapOf("value" to message)), bytes).result["value"] ?: JsonNull
        }
        val gated = apply(message, bytes)
        if (!gated.truncated || "jsonrpc" !in message) return gated.result
        val refusal = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", message["id"] ?: JsonNull)
            put("error", buildJsonObject {
                put("code", -32603)
                put("message", "Reply exceeded the output budget. Inspect receipts before retrying.")
            })
        }
        return if (refusal.toString().encodeToByteArray().size <= bytes) refusal else JsonObject(emptyMap())
    }
}

internal fun approvalNeeded(approval: DoorApproval, workspace: String?): JsonObject = buildJsonObject {
    put("status", "approval_required")
    put("approvalId", approval.id)
    put("provider", approval.provider)
    put("call", approval.call)
    put("effect", approval.effect.name)
    put("expiresInSeconds", (approval.expiresAtEpochMillis - System.currentTimeMillis()) / 1000)
    put("whatToDo", "Nothing was done. A person has to approve this exact call from a terminal: " +
        "`workspace approve${workspace?.let { " --dir $it" }.orEmpty()} --id ${approval.id}`. Then make the same call again with the same arguments. " +
        "Do not try to approve it yourself, and do not change the arguments: the approval is for these and no others.")
}
