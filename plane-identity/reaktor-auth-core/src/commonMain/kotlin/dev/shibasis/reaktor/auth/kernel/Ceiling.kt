package dev.shibasis.reaktor.auth.kernel

import dev.shibasis.reaktor.auth.AuthPolicyEngine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
data class CredentialCeiling(val version: Int = Version, val scopes: Set<String> = emptySet()) {
    val unbounded: Boolean
        get() = scopes.any(::isUnboundedScope)

    fun covers(permission: String): Boolean = AuthPolicyEngine.select().ceilingCovers(scopes, permission)

    internal fun coversScope(permission: String): Boolean = unbounded || permission in scopes ||
        Capability.parse(permission)?.let { wanted ->
            scopes.mapNotNull(Capability::parse).any { it.covers(wanted) }
        } == true

    fun covers(required: Collection<PermissionRef>): Boolean = required.all { covers(it.name) }

    fun narrow(requested: Collection<String>): List<String> = requested.filter(::covers)

    /** Monotonically intersects this ceiling with [other]; the result never exceeds either bound. */
    fun narrow(other: CredentialCeiling): CredentialCeiling {
        if (unbounded) return other
        if (other.unbounded) return this
        return CredentialCeiling(Version, AuthPolicyEngine.select().ceilingNarrow(scopes, other.scopes))
    }

    internal fun intersectScopes(other: Set<String>): Set<String> {
        if (unbounded) return other
        if (other.any(::isUnboundedScope)) return scopes
        val intersected = linkedSetOf<String>()
        intersected += scopes.filter { it in other }
        val leftCaps = scopes.mapNotNull(Capability::parse)
        val rightCaps = other.mapNotNull(Capability::parse)
        for (left in leftCaps) {
            for (right in rightCaps) {
                left.meet(right)?.let { intersected += it.toString() }
            }
        }
        return intersected
    }

    /** Produces a child ceiling bounded by both `this` and [requested] scopes. */
    fun attenuate(requested: Collection<String>): CredentialCeiling =
        narrow(CredentialCeiling(Version, requested.toSet()))

    companion object {
        const val Claim = "ceil"
        const val Version = 1
        val Closed = CredentialCeiling(Version, emptySet())
        private val json = Json { ignoreUnknownKeys = true }

        fun of(claims: JsonObject): CredentialCeiling? {
            val raw = claims[Claim] ?: return null
            return runCatching { json.decodeFromJsonElement(serializer(), raw) }
                .getOrNull()
                ?.takeIf { it.version == Version }
                ?: Closed
        }

        private fun isUnboundedScope(scope: String): Boolean {
            val parsed = Capability.parse(scope) ?: return false
            return parsed.group == Capability.Everything &&
                parsed.action == Capability.Everything &&
                parsed.path.isEmpty()
        }
    }
}

val AuthContext.ceiling: CredentialCeiling? get() = CredentialCeiling.of(claims)
