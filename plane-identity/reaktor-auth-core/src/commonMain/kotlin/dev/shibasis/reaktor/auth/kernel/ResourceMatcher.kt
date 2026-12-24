package dev.shibasis.reaktor.auth.kernel

import dev.shibasis.reaktor.auth.AuthPolicyEngine
import dev.shibasis.reaktor.auth.ResourceMatchQuery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal object ResourceMatcher {
    fun matches(context: AuthContext, required: ResourceRef): Boolean {
        val claimBound = extractClaimResources(context.claims) ?: return false
        return AuthPolicyEngine.select().resourceMatches(
            ResourceMatchQuery(
                boundResources = listOfNotNull(context.resource) + claimBound,
                capabilities = (context.permissions + context.scopes).map(PermissionRef::name),
                contextAppId = context.appId,
                contextTenantId = context.tenantId,
                contextId = context.contextId,
                required = required,
            ),
        )
    }

    fun matches(query: ResourceMatchQuery): Boolean {
        val required = query.required
        if (required.type.isBlank()) return false
        if (required.appId != null && required.appId != query.contextAppId) return false
        if (required.tenantId != null && required.tenantId != query.contextTenantId) return false
        if (required.contextId != null && required.contextId != query.contextId) return false
        if (query.boundResources.isNotEmpty()) return query.boundResources.any { matchesIdentity(it, required) }
        return matchesCapabilityPath(query.capabilities, required)
    }

    private fun matchesIdentity(bound: ResourceRef, required: ResourceRef): Boolean {
        if (bound.type.isBlank() || bound.type != required.type) return false
        if (!matchesScopeDimension(bound.appId, required.appId)) return false
        if (!matchesScopeDimension(bound.tenantId, required.tenantId)) return false
        if (!matchesScopeDimension(bound.contextId, required.contextId)) return false
        return matchesResourceId(bound.id, required.id)
    }

    private fun matchesScopeDimension(boundValue: String?, requiredValue: String?): Boolean =
        boundValue == null || requiredValue == null || boundValue == requiredValue

    private fun matchesResourceId(boundId: String?, requiredId: String?): Boolean =
        if (requiredId == null) {
            boundId == null || boundId == Capability.Everything
        } else {
            boundId == requiredId || boundId == Capability.Everything
        }

    private fun matchesCapabilityPath(capabilities: List<String>, required: ResourceRef): Boolean {
        val target = required.id?.let { "${required.type}:$it" } ?: required.type
        val wildcard = "${required.type}:${Capability.Everything}"
        return capabilities.any { raw ->
            Capability.parse(raw)?.path?.any { segment ->
                segment == target || segment == wildcard
            } == true
        }
    }

    private fun extractClaimResources(claims: JsonObject): List<ResourceRef>? {
        val resolved = mutableListOf<ResourceRef>()
        claims["resource"]?.let { single ->
            resolved += parseResourceObject(single) ?: return null
        }
        claims["resources"]?.let { multiple ->
            val array = multiple as? JsonArray ?: return null
            for (item in array) {
                resolved += parseResourceObject(item) ?: return null
            }
        }
        extractFlatResource(claims, resolved)?.let { return null }
        return resolved
    }

    private fun extractFlatResource(claims: JsonObject, resolved: MutableList<ResourceRef>): Unit? {
        val flatType = claims["resource_type"]
        val flatId = claims["resource_id"]
        if (flatType == null && flatId == null) return null
        val type = flatType.nonBlankString() ?: return Unit
        val id = if (flatId == null) null else flatId.nonBlankString() ?: return Unit
        resolved += ResourceRef(type = type, id = id)
        return null
    }

    private fun parseResourceObject(element: JsonElement): ResourceRef? {
        val obj = element as? JsonObject ?: return null
        val type = obj["type"].nonBlankString() ?: return null
        val rawId = obj["id"]
        val id = if (rawId == null) null else rawId.nonBlankString() ?: return null
        val appId = (obj["appId"] as? JsonPrimitive)?.contentOrNull
        val tenantId = (obj["tenantId"] as? JsonPrimitive)?.contentOrNull
        val contextId = (obj["contextId"] as? JsonPrimitive)?.contentOrNull
        return ResourceRef(type = type, id = id, appId = appId, tenantId = tenantId, contextId = contextId)
    }

    private fun JsonElement?.nonBlankString(): String? =
        (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
}
