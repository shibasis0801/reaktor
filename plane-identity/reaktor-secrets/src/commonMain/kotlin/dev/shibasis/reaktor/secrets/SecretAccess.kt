package dev.shibasis.reaktor.secrets

import kotlinx.serialization.Serializable

/**
 * Redacting secret wrapper that NEVER reveals its underlying value in [toString].
 *
 * Callers must explicitly opt into [reveal] or [unsafeReveal] at the exact boundary where the
 * material is consumed (e.g. signing, TLS handshake, or Authorization header assembly).
 */
class Secret<T>(private val value: T) {
    inline fun <R> reveal(block: (T) -> R): R = block(unsafeReveal())

    fun unsafeReveal(): T = value

    fun <R> map(transform: (T) -> R): Secret<R> = Secret(transform(value))

    override fun toString(): String = REDACTED

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Secret<*>) return false
        val left = value
        val right = other.value
        return when {
            left is ByteArray && right is ByteArray -> constantTimeEquals(left, right)
            left is CharArray && right is CharArray -> constantTimeEquals(left, right)
            left is String && right is String -> constantTimeEquals(left.encodeToByteArray(), right.encodeToByteArray())
            else -> left == right
        }
    }

    override fun hashCode(): Int {
        val current = value
        return when (current) {
            is ByteArray -> current.contentHashCode()
            is CharArray -> current.contentHashCode()
            else -> current?.hashCode() ?: 0
        }
    }

    companion object {
        const val REDACTED: String = "[REDACTED]"

        private fun constantTimeEquals(left: ByteArray, right: ByteArray): Boolean {
            if (left.size != right.size) return false
            var diff = 0
            for (i in left.indices) {
                diff = diff or (left[i].toInt() xor right[i].toInt())
            }
            return diff == 0
        }

        private fun constantTimeEquals(left: CharArray, right: CharArray): Boolean {
            if (left.size != right.size) return false
            var diff = 0
            for (i in left.indices) {
                diff = diff or (left[i].code xor right[i].code)
            }
            return diff == 0
        }
    }
}

fun Secret<ByteArray>.wipe() {
    unsafeReveal().fill(0)
}

fun Secret<CharArray>.wipeChars() {
    unsafeReveal().fill('\u0000')
}

/**
 * Canonical I1 access tiers controlling when a secret or hardware key handle may be unlocked.
 */
@Serializable
enum class SecretAccessTier {
    AfterFirstUnlock,
    UserPresence,
    StrongBiometry,
    AppBound,
    ;

    val requiresInteractivePresence: Boolean
        get() = this == UserPresence || this == StrongBiometry
}

/**
 * Non-secret handle describing a stored key or credential along with its [SecretAccessTier].
 */
@Serializable
data class KeyHandle(
    val ref: SecretRef,
    val tier: SecretAccessTier,
    val hardwareBacked: Boolean = false,
    val exportable: Boolean = false,
) {
    init {
        require(!exportable || tier == SecretAccessTier.AfterFirstUnlock) {
            "Keys under $tier cannot be marked exportable"
        }
    }

    val vaultKey: String get() = ref.uri

    val protection: KeyProtection get() = tier.toKeyProtection()
}

/**
 * Tier-aware [DeviceVault] enforcing [SecretAccessTier] gating before releasing [Secret] bytes.
 */
interface TieredVault : DeviceVault {
    suspend fun writeSecret(handle: KeyHandle, secret: Secret<ByteArray>)

    suspend fun readSecret(
        handle: KeyHandle,
        presenceGate: suspend (SecretAccessTier, KeyHandle) -> Boolean = { tier, _ ->
            tier == SecretAccessTier.AfterFirstUnlock
        },
    ): Result<Secret<ByteArray>>

    suspend fun handleOf(vaultKey: String): KeyHandle?
}
