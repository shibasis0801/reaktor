package dev.shibasis.reaktor.cloudflare.access

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDecision
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.auth.kernel.LocalAuthorizer
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloudflare.vector.TenantNamespace

/** Use the verified context from the host, never a tenant supplied in a request body. */
internal fun AuthContext.authorizedTenant(permission: String): TenantNamespace {
    require(method != AuthMethod.ANONYMOUS && method != AuthMethod.REFRESH_TOKEN)
    require(principal.id.isNotBlank() && appId.isNotBlank() && audience.isNotBlank())
    val tenant = TenantNamespace.of(requireNotNull(tenantId))
    val requirement = AuthRequirement(permissions = setOf(PermissionRef(name = permission)))
        .forKinds(PrincipalKind.USER, PrincipalKind.SERVICE, PrincipalKind.AGENT)
        .inTenant(tenant.value)
    require(LocalAuthorizer.authorize(this, requirement) is AuthDecision.Allow) { "Tenant access denied" }
    require((permissions + scopes).any { it.name == permission }) {
        "Explicit capability '$permission' required"
    }
    return tenant
}
