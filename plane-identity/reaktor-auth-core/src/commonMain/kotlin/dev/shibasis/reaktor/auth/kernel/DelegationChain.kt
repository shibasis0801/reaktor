package dev.shibasis.reaktor.auth.kernel

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Recursive RFC 8693 §4.1 `act` claim representing a chain of delegated actors, outermost first.
 */
@Serializable
data class ActorClaim(
    val sub: String,
    val principalKind: PrincipalKind = PrincipalKind.SERVICE,
    val act: ActorClaim? = null,
) {
    fun depth(): Int {
        var count = 0
        var current: ActorClaim? = this
        while (current != null) {
            count++
            if (count > MAX_DELEGATION_DEPTH + 1) return count
            current = current.act
        }
        return count
    }

    fun chain(): List<PrincipalRef> {
        val out = mutableListOf<PrincipalRef>()
        var current: ActorClaim? = this
        while (current != null && out.size <= MAX_DELEGATION_DEPTH + 1) {
            out += PrincipalRef(current.sub, current.principalKind)
            current = current.act
        }
        return out
    }

    fun nest(actor: PrincipalRef): ActorClaim {
        val next = ActorClaim(sub = actor.id, principalKind = actor.kind, act = this)
        require(next.depth() <= MAX_DELEGATION_DEPTH) {
            "Delegation chain depth ${next.depth()} exceeds maximum $MAX_DELEGATION_DEPTH"
        }
        return next
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("sub", sub)
        put("principal_type", principalKind.name.lowercase())
        if (act != null) put("act", act.toJsonObject())
    }

    fun toClaimMap(): Map<String, Any> = buildMap {
        put("sub", sub)
        put("principal_type", principalKind.name.lowercase())
        if (act != null) put("act", act.toClaimMap())
    }

    companion object {
        const val MAX_DELEGATION_DEPTH: Int = 4

        fun fromJson(element: JsonElement?, depthSeen: Int = 0): ActorClaim? {
            if (depthSeen > MAX_DELEGATION_DEPTH + 1) return null
            val obj = element as? JsonObject ?: return null
            val sub = (obj["sub"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val kind = parseActorKind(obj["principal_type"]) ?: return null
            val nestedElement = obj["act"]
            val nested = if (nestedElement == null) {
                null
            } else {
                fromJson(nestedElement, depthSeen + 1) ?: return null
            }
            return ActorClaim(sub = sub, principalKind = kind, act = nested)
        }

        fun fromMap(raw: Any?, depthSeen: Int = 0): ActorClaim? {
            if (depthSeen > MAX_DELEGATION_DEPTH + 1) return null
            val map = raw as? Map<*, *> ?: return null
            val sub = (map["sub"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val kindRaw = map["principal_type"]
            val kind = when (kindRaw) {
                null -> PrincipalKind.SERVICE
                is String -> PrincipalKind.fromWireName(kindRaw) ?: return null
                else -> return null
            }
            val nestedRaw = map["act"]
            val nested = if (nestedRaw == null) {
                null
            } else {
                fromMap(nestedRaw, depthSeen + 1) ?: return null
            }
            return ActorClaim(sub = sub, principalKind = kind, act = nested)
        }

        private fun parseActorKind(element: JsonElement?): PrincipalKind? {
            if (element == null) return PrincipalKind.SERVICE
            val raw = (element as? JsonPrimitive)?.contentOrNull ?: return null
            return PrincipalKind.fromWireName(raw)
        }
    }
}

/**
 * RFC 8693 §4.4 `may_act` policy constraining which actors may exchange a subject token.
 */
@Serializable
data class MayActConstraint(
    val subjects: Set<String> = emptySet(),
    val clientIds: Set<String> = emptySet(),
    val principalKinds: Set<PrincipalKind> = emptySet(),
    val maxDepth: Int? = null,
) {
    fun allows(actor: PrincipalRef, clientId: String?, nextDepth: Int): Boolean {
        if (nextDepth > ActorClaim.MAX_DELEGATION_DEPTH) return false
        if (maxDepth != null && (maxDepth < 1 || nextDepth > maxDepth)) return false
        if (subjects.isNotEmpty() && actor.id !in subjects) return false
        if (clientIds.isNotEmpty() && (clientId == null || clientId !in clientIds)) return false
        if (principalKinds.isNotEmpty() && actor.kind !in principalKinds) return false
        return true
    }

    fun toClaimMap(): Map<String, Any> = buildMap {
        putSingleOrSorted("sub", subjects)
        putSingleOrSorted("client_id", clientIds)
        putSingleOrSorted("principal_type", principalKinds.map { it.name.lowercase() }.toSet())
        if (maxDepth != null) put("max_depth", maxDepth)
    }

    private fun MutableMap<String, Any>.putSingleOrSorted(key: String, values: Set<String>) {
        when (values.size) {
            0 -> Unit
            1 -> put(key, values.single())
            else -> put(key, values.sorted())
        }
    }

    companion object {
        fun fromMap(raw: Any?): MayActConstraint? {
            val map = raw as? Map<*, *> ?: return null
            val subjects = parseStringSet(map["sub"]) ?: return null
            val clientIds = parseStringSet(map["client_id"]) ?: return null
            val rawKinds = parseStringSet(map["principal_type"]) ?: return null
            val kinds = rawKinds.map { PrincipalKind.fromWireName(it) ?: return null }.toSet()
            val maxDepth = parseMaxDepth(map["max_depth"]) ?: return null
            val resolvedMaxDepth = maxDepth.takeIf { it > 0 }
            if (isUnconstrained(subjects, clientIds, kinds, resolvedMaxDepth)) return null
            return MayActConstraint(subjects, clientIds, kinds, resolvedMaxDepth)
        }

        fun fromJson(element: JsonElement?): MayActConstraint? {
            val obj = element as? JsonObject ?: return null
            val subjects = parseJsonStringSet(obj["sub"]) ?: return null
            val clientIds = parseJsonStringSet(obj["client_id"]) ?: return null
            val rawKinds = parseJsonStringSet(obj["principal_type"]) ?: return null
            val kinds = rawKinds.map { PrincipalKind.fromWireName(it) ?: return null }.toSet()
            val maxDepthElement = obj["max_depth"]
            val maxDepth = if (maxDepthElement == null) {
                null
            } else {
                (maxDepthElement as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
            }
            if (isUnconstrained(subjects, clientIds, kinds, maxDepth)) return null
            return MayActConstraint(subjects, clientIds, kinds, maxDepth)
        }

        private fun isUnconstrained(
            subjects: Set<String>,
            clientIds: Set<String>,
            kinds: Set<PrincipalKind>,
            maxDepth: Int?,
        ): Boolean = subjects.isEmpty() && clientIds.isEmpty() && kinds.isEmpty() && maxDepth == null

        private fun parseStringSet(raw: Any?): Set<String>? = when (raw) {
            null -> emptySet()

            is String -> raw.trim().takeIf { it.isNotEmpty() }?.let(::setOf)

            is Collection<*> -> {
                val values = raw.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }
                if (values.size == raw.size && values.isNotEmpty()) values.toSet() else null
            }

            else -> null
        }

        private fun parseJsonStringSet(element: JsonElement?): Set<String>? = when (element) {
            null -> emptySet()

            is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::setOf)

            is JsonArray -> {
                val values = element.mapNotNull { item ->
                    (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                }
                if (values.size == element.size && values.isNotEmpty()) values.toSet() else null
            }

            else -> null
        }

        private fun parseMaxDepth(raw: Any?): Int? = when (raw) {
            null -> 0
            is Number -> raw.toInt().takeIf { it > 0 }
            else -> null
        }
    }
}
