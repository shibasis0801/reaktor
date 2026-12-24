package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.digest.Sha256
import dev.shibasis.reaktor.state.StateMachine

enum class PseudonymKeyPhase {
    Active,
    VerifyOnly,
    Retired,
}

object PseudonymKeyLifecycle : StateMachine<PseudonymKeyPhase>(
    states = PseudonymKeyPhase.entries,
    entry = setOf(PseudonymKeyPhase.Active),
    finals = setOf(PseudonymKeyPhase.Retired),
) {
    val rotateOut by move(PseudonymKeyPhase.Active, into = PseudonymKeyPhase.VerifyOnly)
    val retire by move(PseudonymKeyPhase.VerifyOnly, into = PseudonymKeyPhase.Retired)
}

class RotatingKeyPseudonymizer(
    keys: Map<String, ByteArray>,
    val activeKeyId: String,
    retiredKeyIds: Set<String> = emptySet(),
) {
    private val keyRing: Map<String, ByteArray>
    private val phases: Map<String, PseudonymKeyPhase>

    init {
        require(keys.isNotEmpty()) { "At least one HMAC key is required" }
        require(activeKeyId in keys) { "Active key '$activeKeyId' missing from key ring" }
        keys.forEach { (id, bytes) ->
            require(id.isNotBlank() && ':' !in id) { "Invalid key id '$id'" }
            require(bytes.size >= MIN_KEY_BYTES) { "HMAC key '$id' must be at least $MIN_KEY_BYTES bytes" }
        }
        keyRing = keys.mapValues { (_, bytes) -> bytes.copyOf() }
        val resolvedPhases = LinkedHashMap<String, PseudonymKeyPhase>()
        for (id in retiredKeyIds) {
            if (id !in keyRing) resolvedPhases[id] = PseudonymKeyPhase.Retired
        }
        for (id in keyRing.keys) {
            resolvedPhases[id] = if (id == activeKeyId) PseudonymKeyPhase.Active else PseudonymKeyPhase.VerifyOnly
        }
        phases = resolvedPhases
    }

    val keyIds: Set<String>
        get() = keyRing.keys

    fun keyPhase(keyId: String): PseudonymKeyPhase? = phases[keyId]

    /** Mints a pseudonym. Only the active key mints; a rotated-out key can still [verify] what it minted. */
    fun pseudonymize(rawUserId: String, keyId: String = activeKeyId): String {
        require(rawUserId.isNotBlank()) { "User id must not be blank" }
        val key = keyRing[keyId] ?: throw IllegalArgumentException("Unknown pseudonymizer key '$keyId'")
        require(phases[keyId] == PseudonymKeyPhase.Active) { "Key '$keyId' only verifies; the active key mints" }
        val digest = hmacSha256(key, rawUserId.encodeToByteArray())
        return "$keyId:${digest.toLowerHex()}"
    }

    fun pseudonymizeOrNull(rawUserId: String?): String? =
        rawUserId?.takeIf { it.isNotBlank() }?.let { pseudonymize(it) }

    /** The install identity with its raw install id replaced by a pseudonym, so an export cannot carry the id. */
    fun pseudonymize(identity: AnonymousEventIdentity): AnonymousEventIdentity =
        identity.copy(id = pseudonymize(identity.id))

    fun verify(rawUserId: String, pseudonym: String): Boolean {
        val separator = pseudonym.indexOf(':')
        if (separator <= 0 || rawUserId.isBlank()) return false
        val keyId = pseudonym.substring(0, separator)
        val expectedHex = pseudonym.substring(separator + 1)
        val key = keyRing[keyId] ?: return false
        val actualHex = hmacSha256(key, rawUserId.encodeToByteArray()).toLowerHex()
        return constantTimeEquals(actualHex, expectedHex)
    }

    fun rotate(nextKeyId: String, nextKey: ByteArray): RotatingKeyPseudonymizer {
        require(nextKeyId !in keyRing && phases[nextKeyId] != PseudonymKeyPhase.Retired) {
            "Key id '$nextKeyId' was already used"
        }
        PseudonymKeyLifecycle.step(PseudonymKeyPhase.Active, PseudonymKeyLifecycle.rotateOut)
        val retired = phases.filterValues { it == PseudonymKeyPhase.Retired }.keys
        return RotatingKeyPseudonymizer(
            keys = keyRing + (nextKeyId to nextKey.copyOf()),
            activeKeyId = nextKeyId,
            retiredKeyIds = retired,
        )
    }

    fun retire(keyId: String): RotatingKeyPseudonymizer {
        val current = phases[keyId] ?: throw IllegalArgumentException("Unknown pseudonymizer key '$keyId'")
        PseudonymKeyLifecycle.step(current, PseudonymKeyLifecycle.retire)
        val retired = phases.filterValues { it == PseudonymKeyPhase.Retired }.keys + keyId
        return RotatingKeyPseudonymizer(
            keys = keyRing - keyId,
            activeKeyId = activeKeyId,
            retiredKeyIds = retired,
        )
    }

    override fun toString(): String =
        "RotatingKeyPseudonymizer(activeKeyId=$activeKeyId, keyCount=${keyRing.size})"

    companion object {
        const val MIN_KEY_BYTES: Int = 16
    }
}

private fun constantTimeEquals(left: String, right: String): Boolean =
    Sha256.constantTimeEquals(left, right)

private fun ByteArray.toLowerHex(): String = Sha256.toLowerHex(this)

internal fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray =
    Sha256.hmac(key, message)

internal fun sha256(input: ByteArray): ByteArray = Sha256.digest(input)
