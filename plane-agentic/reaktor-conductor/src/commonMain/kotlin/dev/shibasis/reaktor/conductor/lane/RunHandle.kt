package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.serialization.Serializable

@Serializable
enum class NativeAddressState {
    Pending,
    Published,
    Unavailable,
}

@Serializable
data class QualifiedRunRef(
    val ownerId: String,
    val runId: String,
) {
    init {
        require(OwnerIdRegex.matches(ownerId) && ownerId != "." && ownerId != "..") { "Invalid ownerId '$ownerId'" }
        require(RunIdRegex.matches(runId) && runId != "." && runId != "..") { "Invalid runId '$runId'" }
    }

    val qualifiedId: String get() = "$OWNER_PREFIX$ownerId$SEPARATOR$RUN_PREFIX$runId"

    override fun toString(): String = qualifiedId

    companion object {
        const val OWNER_PREFIX = "owner:"
        const val RUN_PREFIX = "run:"
        const val SEPARATOR = "/"
        private val OwnerIdRegex = Regex("[a-f0-9]{16,128}|[a-zA-Z0-9._-]{1,128}")
        private val RunIdRegex = Regex("[a-zA-Z0-9._-]{1,128}")

        fun parse(value: String): QualifiedRunRef? {
            if (!value.startsWith(OWNER_PREFIX)) return null
            val divider = value.indexOf(SEPARATOR)
            if (divider <= OWNER_PREFIX.length) return null
            val ownerId = value.substring(OWNER_PREFIX.length, divider)
            val tail = value.substring(divider + 1)
            if (!tail.startsWith(RUN_PREFIX)) return null
            val runId = tail.removePrefix(RUN_PREFIX)
            if (!OwnerIdRegex.matches(ownerId) || ownerId == "." || ownerId == "..") return null
            if (!RunIdRegex.matches(runId) || runId == "." || runId == "..") return null
            return QualifiedRunRef(ownerId, runId)
        }
    }
}

/**
 * Immediate owner-qualified handle returned upon run admission while native vendor addresses
 * publish asynchronously as the provider session binds.
 */
@Serializable
data class RunHandle(
    val ownerId: String,
    val ownerRoot: String,
    val runId: String,
    val provider: RuntimeKind? = null,
    val threadId: String? = null,
    val revision: Long = 1L,
    val nativeAddress: String? = null,
    val nativeAddressState: NativeAddressState = NativeAddressState.Pending,
) {
    init {
        QualifiedRunRef(ownerId, runId)
        require(isSafeOwnerRoot(ownerRoot)) { "ownerRoot must be non-blank and free of '..' segments" }
        require(revision >= 1L) { "revision must be positive" }
        require(nativeAddress == null || NativeAddressRegex.matches(nativeAddress)) {
            "Invalid nativeAddress '$nativeAddress'"
        }
        require(nativeAddressState != NativeAddressState.Published || nativeAddress != null) {
            "Published nativeAddressState requires a non-null nativeAddress"
        }
        require(nativeAddressState == NativeAddressState.Published || nativeAddress == null) {
            "Only Published handles may carry a nativeAddress"
        }
    }

    val ref: QualifiedRunRef get() = QualifiedRunRef(ownerId, runId)

    val qualifiedId: String get() = ref.qualifiedId

    fun withNativeAddress(address: String, nextRevision: Long = revision): RunHandle {
        require(nextRevision >= revision) { "Handle revision must be monotonic" }
        return copy(
            revision = nextRevision,
            nativeAddress = address,
            nativeAddressState = NativeAddressState.Published,
        )
    }

    fun markUnavailable(nextRevision: Long = revision): RunHandle {
        require(nextRevision >= revision) { "Handle revision must be monotonic" }
        return copy(
            revision = nextRevision,
            nativeAddress = null,
            nativeAddressState = NativeAddressState.Unavailable,
        )
    }

    companion object {
        private val NativeAddressRegex = Regex("(claude|codex|agy):[a-zA-Z0-9._-]{1,200}")

        fun isNativeAddress(address: String): Boolean = NativeAddressRegex.matches(address)

        private fun isSafeOwnerRoot(root: String): Boolean {
            if (root.isBlank() || '\u0000' in root) return false
            return root.replace('\\', '/').split('/').none { it == ".." }
        }
    }
}
