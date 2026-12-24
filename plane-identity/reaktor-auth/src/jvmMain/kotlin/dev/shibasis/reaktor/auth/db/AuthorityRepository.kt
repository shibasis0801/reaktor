package dev.shibasis.reaktor.auth.db

import dev.shibasis.reaktor.auth.*
import dev.shibasis.reaktor.auth.Membership
import dev.shibasis.reaktor.auth.kernel.*
import dev.shibasis.reaktor.auth.runtime.ports.*
import dev.shibasis.reaktor.db.service.CrudRepository
import dev.shibasis.reaktor.db.service.ExposedAdapter
import dev.shibasis.reaktor.service.Request
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.util.UUID
import kotlin.time.Clock
import org.jetbrains.exposed.v1.core.inList

/** No role names or memberships are trusted from an incoming token. */
class AuthorityRepository(adapter: ExposedAdapter) : CrudRepository(adapter), AuthAuthorityDirectory {
    private data class ScopedRole(val id: UUID, val name: String, val tenantId: String?, val contextId: String?) {
        fun matches(membership: Membership): Boolean =
            (tenantId == null || tenantId == membership.tenantId) &&
                (contextId == null || contextId == membership.contextId) &&
                (name != "superadmin" || (tenantId != null && tenantId == membership.tenantId))
    }

    override suspend fun snapshot(request: Request, principalId: UUID, sessionId: UUID, sourceAppId: UUID): Result<ActiveAuthoritySession?> = request.sql {
        val now = Clock.System.now()
        val principal = (AuthPrincipals innerJoin AuthIdentities).selectAll().where {
            (AuthPrincipals.id eq principalId) and (AuthPrincipals.status eq PrincipalStatus.ACTIVE) and
                (AuthPrincipals.kind eq PrincipalKind.USER) and (AuthIdentities.status eq IdentityStatus.ACTIVE)
        }.singleOrNull()?.let(AuthPrincipals::toDto) ?: return@sql null
        val session = Sessions.selectAll().where {
            (Sessions.id eq sessionId) and (Sessions.principalId eq principalId) and
                (Sessions.appId eq sourceAppId) and (Sessions.expiresAt greater now)
        }.singleOrNull()?.let(Sessions::toDto) ?: return@sql null
        // Family replay revokes refresh tokens; logout also expires the session itself.
        val hasLiveRefresh = RefreshTokens.selectAll().where {
            (RefreshTokens.sessionId eq sessionId) and (RefreshTokens.revokedAt.isNull()) and (RefreshTokens.expiresAt greater now)
        }.limit(1).any()
        if (!hasLiveRefresh) return@sql null
        val principalIds = AuthPrincipals.selectAll().where {
            (AuthPrincipals.identityId eq UUID.fromString(principal.identityId)) and
                (AuthPrincipals.status eq PrincipalStatus.ACTIVE) and (AuthPrincipals.kind eq PrincipalKind.USER)
        }.map { it[AuthPrincipals.id].value }
        val memberships = Memberships.selectAll().where {
            (Memberships.principalId inList principalIds) and (Memberships.status eq MembershipStatus.ACTIVE)
        }.map(Memberships::toDto)
        val tenantIds = memberships.mapNotNull { it.tenantId?.let(UUID::fromString) }.toSet()
        val tenants = if (tenantIds.isEmpty()) emptyMap() else Tenants.selectAll().where {
            (Tenants.id inList tenantIds) and (Tenants.status eq MembershipStatus.ACTIVE)
        }.associate { it[Tenants.id].value.toString() to Tenants.toDto(it) }
        val contextIds = memberships.mapNotNull { it.contextId?.let(UUID::fromString) }.toSet()
        val contexts = if (contextIds.isEmpty()) emptyMap() else Contexts.select(Contexts.id, Contexts.appId)
            .where { Contexts.id inList contextIds }
            .associate { it[Contexts.id].value.toString() to it[Contexts.appId].value.toString() }
        val validMemberships = memberships.filter { membership ->
            (membership.tenantId == null || tenants[membership.tenantId]?.appId == membership.appId) &&
                (membership.contextId == null || contexts[membership.contextId] == membership.appId)
        }
        if (validMemberships.none {
                it.principalId == principal.id && it.appId == session.appId &&
                    it.tenantId == session.tenantId && it.contextId == session.contextId
            }) return@sql null
        val grantMemberships = validMemberships.filter { it.tenantId != null }
        if (grantMemberships.isEmpty()) return@sql ActiveAuthoritySession(principal, session, emptyList())

        val appIds = grantMemberships.map { UUID.fromString(it.appId) }.toSet()
        val apps = Apps.select(Apps.id, Apps.name).where { Apps.id inList appIds }
            .associate { it[Apps.id].value.toString() to it[Apps.name] }
        val grantPrincipalIds = grantMemberships.map { UUID.fromString(it.principalId) }.toSet()
        val rolesByPrincipalAndApp = (PrincipalRoles innerJoin Roles)
            .select(PrincipalRoles.principalId, Roles.appId, Roles.id, Roles.name, PrincipalRoles.tenantId, PrincipalRoles.contextId)
            .where { (PrincipalRoles.principalId inList grantPrincipalIds) and (Roles.appId inList appIds) }
            .groupBy(
                keySelector = { it[PrincipalRoles.principalId].value.toString() to it[Roles.appId].value.toString() },
                valueTransform = {
                    ScopedRole(it[Roles.id].value, it[Roles.name], it[PrincipalRoles.tenantId]?.value?.toString(),
                        it[PrincipalRoles.contextId]?.value?.toString())
                },
            )
        val roleIds = rolesByPrincipalAndApp.values.flatten().map { it.id }.toSet()
        val permissionsByRoleAndApp = if (roleIds.isEmpty()) emptyMap() else (RolePermissions innerJoin Permissions)
            .select(RolePermissions.roleId, Permissions.appId, Permissions.name)
            .where { RolePermissions.roleId inList roleIds }
            .groupBy({ it[RolePermissions.roleId].value to it[Permissions.appId].value.toString() }, { it[Permissions.name] })

        val grants = grantMemberships.mapNotNull { membership ->
            val tenant = tenants[membership.tenantId] ?: return@mapNotNull null
            val scopedRoles = rolesByPrincipalAndApp[membership.principalId to membership.appId].orEmpty()
                .filter { it.matches(membership) }
            val roles = scopedRoles.map { it.name }.distinct().sorted()
            if (roles.isEmpty()) return@mapNotNull null
            val permissions = scopedRoles.flatMap { permissionsByRoleAndApp[it.id to membership.appId].orEmpty() }
                .distinct().sorted()
            ResolvedAuthorityGrant(AuthorityGrant(AuthorityTarget(membership.appId, tenant.id, membership.contextId),
                apps[membership.appId] ?: return@mapNotNull null, tenant.name, roles), permissions, membership.principalId)
        }.distinctBy { it.grant.target to it.principalId }
        ActiveAuthoritySession(principal, session, grants)
    }
}
