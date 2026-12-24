package dev.shibasis.reaktor.web

import kotlinx.serialization.Serializable

/**
 * Monotonically ordered credential ceiling for Tier-2 sandboxed web plugins.
 *
 * A [WebGrant] with ceiling `C` may only authorize operations requiring ceiling `R <= C`.
 */
@Serializable
enum class CredentialCeiling {
    None,
    ReadOnly,
    ScopedWrite,
    Interactive,
    ;

    fun permits(required: CredentialCeiling): Boolean = this >= required
}

/**
 * Capability evaluation outcome for a Tier-2 web bundle operation or network request.
 */
sealed interface SandboxDecision {
    data object Admitted : SandboxDecision

    data class Denied(val code: String, val reason: String) : SandboxDecision
}

/**
 * Enforces capability-scoped [WebGrant] bounds against a mounted [WebApp] bundle:
 * principal/app/revision identity, origin containment, declared & granted tool allowlists,
 * credential ceiling, and grant expiration.
 */
object SandboxGuard {
    internal val TOOL_NAME_REGEX = Regex("^[a-zA-Z0-9._:-]{1,96}$")

    fun evaluateOperation(
        app: WebApp,
        grant: WebGrant?,
        operation: String,
        requiredCeiling: CredentialCeiling = CredentialCeiling.None,
        nowEpochMillis: Long = 0L,
    ): SandboxDecision {
        val active = grant ?: return SandboxDecision.Denied("denied", "No active grant")
        if (active.appId != app.id || active.revision != app.revision) {
            return SandboxDecision.Denied("denied", "Grant does not match mounted bundle revision")
        }
        val expiry = active.expiresAtEpochMillis
        if (expiry != null && nowEpochMillis > expiry) {
            return SandboxDecision.Denied("grant_expired", "Grant expired at $expiry")
        }
        if (!originWithinGrant(app, active)) {
            return SandboxDecision.Denied("origin_denied", "Bundle network origins exceed grant allowedOrigins")
        }
        if (!active.credentialCeiling.permits(app.requestedCeiling) ||
            !active.credentialCeiling.permits(requiredCeiling)
        ) {
            return SandboxDecision.Denied(
                code = "credential_ceiling_exceeded",
                reason = "Required ceiling exceeds grant ceiling ${active.credentialCeiling}",
            )
        }
        if (!toolPermitted(app, active, operation)) {
            return SandboxDecision.Denied("tool_denied", "Operation '$operation' is outside granted tools")
        }
        if (operation !in active.operations) {
            return SandboxDecision.Denied("denied", "Operation '$operation' is not in granted operations")
        }
        return SandboxDecision.Admitted
    }

    fun allowsNetworkOrigin(app: WebApp, grant: WebGrant?, url: String): Boolean {
        val origin = webOrigin(url) ?: return false
        if (origin == app.origin && url.startsWith("${app.origin}/${app.revision}/")) return true
        if (!origin.startsWith("https://")) return false
        if (origin !in app.networkOrigins) return false
        val active = grant ?: return !app.sandboxed
        return (!app.sandboxed && active.allowedOrigins.isEmpty()) || origin in active.allowedOrigins
    }

    private fun originWithinGrant(app: WebApp, grant: WebGrant): Boolean {
        if (app.networkOrigins.isEmpty()) return true
        if (app.sandboxed) return app.networkOrigins.all { it in grant.allowedOrigins }
        return grant.allowedOrigins.isEmpty() || app.networkOrigins.all { it in grant.allowedOrigins }
    }

    private fun toolPermitted(app: WebApp, grant: WebGrant, operation: String): Boolean {
        val declaredOk = app.declaredTools.isEmpty() || operation in app.declaredTools
        if (!declaredOk) return false
        if (app.sandboxed) return operation in grant.allowedTools
        return grant.allowedTools.isEmpty() || operation in grant.allowedTools
    }
}

/**
 * Verdict from [ReplayWindow.admit] for an inbound bridge envelope.
 */
sealed interface ReplayVerdict {
    data object Accepted : ReplayVerdict
    data object Duplicate : ReplayVerdict
    data object Stale : ReplayVerdict
    data object InvalidSequence : ReplayVerdict
    data object MissingSequence : ReplayVerdict
}

/**
 * Fixed-memory monotonic sliding-window replay guard for long-lived bridge sessions.
 *
 * Replaces the fixed 1,024-message connection cutoff with an RFC 6479-style sliding bitmap
 * for sequenced envelopes and a fixed-size sliding identifier ring for legacy unsequenced traffic.
 */
class ReplayWindow(val windowSize: Int = DEFAULT_WINDOW_SIZE) {
    private val bitmap = LongArray((windowSize + BITS_PER_WORD - 1) / BITS_PER_WORD)
    private val idRing = arrayOfNulls<String>(windowSize)
    private val recentIds = HashSet<String>(windowSize)
    private var ringCursor: Int = 0
    private var sequenceMode: Boolean = false

    var highestSequence: Long = 0L
        private set

    var acceptedCount: Long = 0L
        private set

    init {
        require(windowSize in MIN_WINDOW_SIZE..MAX_WINDOW_SIZE) {
            "windowSize must be in $MIN_WINDOW_SIZE..$MAX_WINDOW_SIZE; received $windowSize"
        }
    }

    fun admit(id: String, sequence: Long? = null): ReplayVerdict {
        if (id in recentIds) return ReplayVerdict.Duplicate
        if (sequence == null) {
            if (sequenceMode) return ReplayVerdict.MissingSequence
            recordId(id)
            acceptedCount++
            return ReplayVerdict.Accepted
        }
        val rejection = checkSequence(sequence)
        if (rejection != null) return rejection
        commitSequence(sequence)
        sequenceMode = true
        recordId(id)
        acceptedCount++
        return ReplayVerdict.Accepted
    }

    private fun checkSequence(sequence: Long): ReplayVerdict? {
        if (sequence <= 0L) return ReplayVerdict.InvalidSequence
        if (sequence > highestSequence) return null
        val delta = highestSequence - sequence
        if (delta >= windowSize.toLong()) return ReplayVerdict.Stale
        return if (isBitSet(sequence)) ReplayVerdict.Duplicate else null
    }

    private fun commitSequence(sequence: Long) {
        if (sequence > highestSequence) {
            val shift = sequence - highestSequence
            if (shift >= windowSize.toLong()) {
                bitmap.fill(0L)
            } else {
                repeat(shift.toInt()) { i -> clearBit(highestSequence + i + 1L) }
            }
            highestSequence = sequence
        }
        setBit(sequence)
    }

    private fun recordId(id: String) {
        val evicted = idRing[ringCursor]
        if (evicted != null) {
            recentIds.remove(evicted)
        }
        idRing[ringCursor] = id
        recentIds.add(id)
        ringCursor = (ringCursor + 1) % windowSize
    }

    private fun slotOf(sequence: Long): Int = ((sequence - 1L) % windowSize.toLong()).toInt()

    private fun isBitSet(sequence: Long): Boolean {
        val slot = slotOf(sequence)
        return (bitmap[slot ushr 6] and (1L shl (slot and 63))) != 0L
    }

    private fun setBit(sequence: Long) {
        val slot = slotOf(sequence)
        bitmap[slot ushr 6] = bitmap[slot ushr 6] or (1L shl (slot and 63))
    }

    private fun clearBit(sequence: Long) {
        val slot = slotOf(sequence)
        bitmap[slot ushr 6] = bitmap[slot ushr 6] and (1L shl (slot and 63)).inv()
    }

    companion object {
        const val MIN_WINDOW_SIZE: Int = 64
        const val DEFAULT_WINDOW_SIZE: Int = 1024
        const val MAX_WINDOW_SIZE: Int = 65_536
        private const val BITS_PER_WORD: Int = 64
    }
}
