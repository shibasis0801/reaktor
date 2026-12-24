package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.api.*
import dev.shibasis.reaktor.auth.db.AuthorityRepository
import dev.shibasis.reaktor.auth.db.roleScope
import dev.shibasis.reaktor.auth.kernel.*
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeGraph
import dev.shibasis.reaktor.auth.services.NewSession
import dev.shibasis.reaktor.core.framework.EMPTY_JSON
import dev.shibasis.reaktor.core.network.StatusCode
import dev.shibasis.reaktor.db.service.ExposedAdapter
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID
import kotlin.test.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery

class AuthorityServiceTest {
    @BeforeTest fun setup() = AuthDbFixture.ensure()

    @Test fun resolvesFreshTenantSuperadminAcrossApplicationsForTheSameIdentity() = runBlocking {
        val fx = fixture()
        val grants = fx.runtime.api.authorityGrants(fx.grants())
        assertEquals(StatusCode.OK, grants.statusCode)
        assertEquals(listOf(fx.target), grants.grants.map { it.target })
        val response = fx.runtime.api.authorityResolve(fx.resolve("data:admin:future-permission"))
        assertEquals(StatusCode.OK, response.statusCode)
        val resolution = assertNotNull(response.resolution)
        assertEquals(fx.targetPrincipal, resolution.context.principal.id)
        assertEquals(fx.identity, resolution.context.identityId)
        assertEquals(fx.target.appId, resolution.context.appId)
        assertEquals(fx.target.tenantId, resolution.context.tenantId)
        assertEquals("PROD", resolution.environment)
        assertTrue(resolution.expiresAtEpochMillis <= System.currentTimeMillis() + 60_000)
        assertNotNull(fx.runtime.jwt.verifier.verifyReaktorToken(resolution.accessToken, listOf(fx.target.appId)).getOrNull())
        assertTrue(fx.runtime.jwt.verifier.verifyReaktorToken(resolution.accessToken, listOf(fx.sourceApp)).isFailure)
        assertEquals(AuthDecision.Allow(resolution.context), LocalAuthorizer.authorize(resolution.context,
            AuthRequirement(permissions = setOf(PermissionRef(name = "some:new:permission")))))
        val audit = AuthDbFixture.auditEvents().last { it.sessionId == fx.session.sessionId }
        assertEquals(fx.sourcePrincipal, audit.actorPrincipalId)
        assertEquals(fx.targetPrincipal, audit.subjectPrincipalId)
        assertFalse(response.toString().contains(resolution.accessToken))
    }

    @Test fun incomingRolesCannotCreateGrantsOrCrossASelectedTenantBoundary() = runBlocking {
        val fx = fixture()
        val otherTenant = AuthDbFixture.seedTenant(fx.target.appId)
        assertEquals(StatusCode.FORBIDDEN, fx.runtime.api.authorityResolve(fx.resolve().copy(target = fx.target.copy(tenantId = otherTenant))).statusCode)
        assertEquals(StatusCode.FORBIDDEN, fx.runtime.api.authorityResolve(fx.resolve().copy(target = fx.target.copy(appId = fx.sourceApp))).statusCode)
        transaction { PrincipalRoles.update({ PrincipalRoles.principalId eq UUID.fromString(fx.targetPrincipal) }) { it[PrincipalRoles.tenantId] = null } }
        assertEquals(StatusCode.FORBIDDEN, fx.runtime.api.authorityResolve(fx.resolve()).statusCode,
            "An unscoped superadmin assignment must not become authority over every tenant")
    }

    @Test fun sourceLogoutAndCurrentMembershipRevocationTakeEffectBeforeAnotherResolution() = runBlocking {
        val fx = fixture()
        assertEquals(StatusCode.OK, fx.runtime.api.authorityResolve(fx.resolve()).statusCode)
        transaction { Memberships.update({ Memberships.principalId eq UUID.fromString(fx.targetPrincipal) }) { it[Memberships.status] = MembershipStatus.SUSPENDED } }
        assertEquals(StatusCode.FORBIDDEN, fx.runtime.api.authorityResolve(fx.resolve()).statusCode)
        fx.runtime.sessionLifecycle.revokeByRefreshToken(fx.session.rawRefreshToken)
        assertEquals(StatusCode.UNAUTHORIZED, fx.runtime.api.authorityGrants(fx.grants()).statusCode)
    }

    @Test fun missingExpiredServiceOrWrongAudienceCredentialsCannotResolveAuthority() = runBlocking {
        val fx = fixture()
        assertEquals(StatusCode.UNAUTHORIZED, fx.runtime.api.authorityGrants(fx.grants().copy(headers = mutableMapOf())).statusCode)
        assertEquals(StatusCode.UNAUTHORIZED, fx.runtime.api.authorityGrants(fx.grants().copy(sourceAppId = fx.target.appId)).statusCode)
        val expired = fx.runtime.jwt.minter.mintAccessToken(fx.sourcePrincipal, fx.sourceApp, emptyList(),
            sessionId = fx.session.sessionId, expirationMs = -1000)
        assertEquals(StatusCode.UNAUTHORIZED, fx.runtime.api.authorityGrants(fx.grants().copy(headers = bearer(expired))).statusCode)
        val service = fx.runtime.jwt.minter.mintServiceToken(fx.sourcePrincipal, fx.sourceApp, listOf("*"))
        assertEquals(StatusCode.UNAUTHORIZED, fx.runtime.api.authorityGrants(fx.grants().copy(headers = bearer(service))).statusCode)
        assertEquals(StatusCode.BAD_REQUEST, fx.runtime.api.authorityResolve(fx.resolve(" ")).statusCode)
    }

    @Test fun unrelatedIdentityAndDisabledTenantNeverAppearInAuthorityInventory() = runBlocking {
        val fx = fixture()
        val otherUser = AuthDbFixture.seedUser(fx.target.appId)
        AuthDbFixture.grantPermissions(otherUser, fx.target.appId, emptyList(), "superadmin")
        assertEquals(1, fx.runtime.api.authorityGrants(fx.grants()).grants.size)
        transaction { Tenants.update({ Tenants.id eq UUID.fromString(fx.target.tenantId) }) { it[Tenants.status] = MembershipStatus.SUSPENDED } }
        assertTrue(fx.runtime.api.authorityGrants(fx.grants()).grants.isEmpty())
        assertEquals(StatusCode.FORBIDDEN, fx.runtime.api.authorityResolve(fx.resolve()).statusCode)
    }

    @Test fun snapshotKeepsScopedGrantsAndUsesTenSelectsAsMembershipsGrow() = runBlocking<Unit> {
        val fx = fixture()
        val app = fx.target.appId
        val scoped = fx.target.copy(contextId = seedContext(app))
        val otherTenant = fx.target.copy(tenantId = AuthDbFixture.seedTenant(app))
        val secondApp = AuthDbFixture.seedApp("second app")
        val second = AuthorityTarget(secondApp, AuthDbFixture.seedTenant(secondApp, "second tenant"))
        val secondPrincipal = AuthDbFixture.seedUserPrincipalForIdentity(fx.identity, secondApp, second.tenantId)
        val secondContext = second.copy(contextId = seedContext(secondApp))
        addMembership(fx.targetPrincipal, scoped)
        addMembership(fx.targetPrincipal, scoped)
        addMembership(fx.targetPrincipal, otherTenant)
        addMembership(fx.targetPrincipal, fx.target.copy(contextId = secondContext.contextId))
        addMembership(secondPrincipal, secondContext)

        AuthDbFixture.grantPermissions(fx.targetPrincipal, app, listOf("write", "read", "read"), "editor")
        AuthDbFixture.grantPermissions(fx.targetPrincipal, app, listOf("audit", "read"), "auditor")
        AuthDbFixture.grantPermissions(fx.targetPrincipal, app, listOf("unscoped-admin"), "superadmin")
        AuthDbFixture.grantPermissions(secondPrincipal, secondApp, listOf("second-read"), "reader")
        transaction {
            val auditor = Roles.select(Roles.id).where { (Roles.appId eq UUID.fromString(app)) and (Roles.name eq "auditor") }
            PrincipalRoles.update({ PrincipalRoles.roleId inSubQuery auditor }) {
                it[PrincipalRoles.tenantId] = Tenants.entityId(UUID.fromString(scoped.tenantId))
                it[PrincipalRoles.contextId] = Contexts.entityId(UUID.fromString(scoped.contextId))
            }
            val editor = Roles.select(Roles.id)
                .where { (Roles.appId eq UUID.fromString(app)) and (Roles.name eq "editor") }.single()[Roles.id]
            val otherPermission = Permissions.select(Permissions.id)
                .where { (Permissions.appId eq UUID.fromString(secondApp)) and (Permissions.name eq "second-read") }
                .single()[Permissions.id]
            RolePermissions.insert {
                it[roleId] = editor
                it[permissionId] = otherPermission
                it[data] = EMPTY_JSON
            }
        }
        val unrelatedApp = AuthDbFixture.seedApp()
        val unrelatedTenant = AuthDbFixture.seedTenant(unrelatedApp)
        val unrelatedContext = seedContext(unrelatedApp)
        val initialTargets = listOf(fx.target, scoped, otherTenant).map { it to fx.targetPrincipal } +
            listOf(second, secondContext).map { it to secondPrincipal }
        val expected = initialTargets.associate { (target, principal) -> target to scopedRolesAndPermissions(target, principal) }

        AuthDbFixture.traceSql { database, statements ->
            val directory = AuthorityRepository(ExposedAdapter(database, database))
            suspend fun snapshot() = assertNotNull(directory.snapshot(
                fx.grants(), UUID.fromString(fx.sourcePrincipal), UUID.fromString(fx.session.sessionId),
                UUID.fromString(fx.sourceApp),
            ).getOrThrow()).grants
            val initial = snapshot()
            val initialSelects = statements.filter { it.startsWith("SELECT", ignoreCase = true) }
            assertEquals(10, initialSelects.size)
            assertEquals(initialTargets.size, initial.size)
            assertEquals(expected, initial.associate { it.grant.target to (it.grant.roles to it.permissions) })
            assertEquals(listOf("editor"), initial.single { it.grant.target == otherTenant }.grant.roles)
            val secondGrant = initial.single { it.grant.target == second }.grant
            assertEquals("second app", secondGrant.appName)
            assertEquals("second tenant", secondGrant.tenantName)

            val moreTargets = List(24) { second.copy(contextId = seedContext(secondApp)) }
            moreTargets.forEach { addMembership(secondPrincipal, it) }
            val offset = statements.size
            val expanded = snapshot()
            val expandedSelects = statements.drop(offset).filter { it.startsWith("SELECT", ignoreCase = true) }
            assertEquals(initialSelects.size, expandedSelects.size)
            assertEquals(initial.size + moreTargets.size, expanded.size)
            assertTrue(expanded.filter { it.grant.target in moreTargets }.all {
                it.principalId == secondPrincipal && it.grant.roles == listOf("reader") && it.permissions == listOf("second-read")
            })
            for ((table, referenced, unrelated) in listOf(
                Triple("app", secondApp, unrelatedApp),
                Triple("tenant", second.tenantId, unrelatedTenant),
                Triple("context", secondContext.contextId, unrelatedContext),
            )) {
                val select = expandedSelects.map { it.replace("\"", "").lowercase() }
                    .single { " from $table where " in it }
                assertTrue("$table.id in (" in select, select)
                assertContains(select, requireNotNull(referenced))
                assertFalse(unrelated in select, select)
            }
        }
    }

    @Test fun snapshotSkipsScopeQueriesForAnUnscopedSession() = runBlocking<Unit> {
        val sourceApp = AuthDbFixture.seedApp()
        val principal = AuthDbFixture.seedUser(sourceApp)
        val session = AuthRuntimeGraph.create(AuthDbFixture.adapter()).sessionLifecycle.createSession(principal, sourceApp)
        AuthDbFixture.traceSql { database, statements ->
            val directory = AuthorityRepository(ExposedAdapter(database, database))
            val snapshot = assertNotNull(directory.snapshot(
                AuthorityGrantsRequest(sourceApp), UUID.fromString(principal), UUID.fromString(session.sessionId),
                UUID.fromString(sourceApp),
            ).getOrThrow())
            assertTrue(snapshot.grants.isEmpty())
            assertEquals(5, statements.count { it.startsWith("SELECT", ignoreCase = true) })
        }
    }

    private fun seedContext(app: String): String = transaction {
        val id = UUID.randomUUID()
        Contexts.insert {
            it[Contexts.id] = Contexts.entityId(id)
            it.fields(Context(id.toString(), "context", app, EMPTY_JSON))
        }
        id.toString()
    }

    private fun addMembership(principal: String, target: AuthorityTarget) = transaction {
        val id = UUID.randomUUID()
        Memberships.insert {
            it[Memberships.id] = Memberships.entityId(id)
            it.fields(Membership(id.toString(), principal, target.appId, target.tenantId, target.contextId,
                profile = EMPTY_JSON, data = EMPTY_JSON))
        }
    }

    private fun scopedRolesAndPermissions(target: AuthorityTarget, principal: String): Pair<List<String>, List<String>> = transaction {
        val appId = UUID.fromString(target.appId)
        val principalId = UUID.fromString(principal)
        val roles = (PrincipalRoles innerJoin Roles).selectAll().where {
            (PrincipalRoles.principalId eq principalId) and (Roles.appId eq appId) and roleScope(target.tenantId, target.contextId)
        }.map { it[Roles.name] }.distinct().sorted()
        val permissions = (PrincipalRoles innerJoin Roles innerJoin RolePermissions innerJoin Permissions).selectAll().where {
            (PrincipalRoles.principalId eq principalId) and (Roles.appId eq appId) and
                (Permissions.appId eq appId) and roleScope(target.tenantId, target.contextId)
        }.map { it[Permissions.name] }.distinct().sorted()
        roles to permissions
    }

    private suspend fun fixture(): Fixture {
        val runtime = AuthRuntimeGraph.create(AuthDbFixture.adapter())
        val sourceApp = AuthDbFixture.seedApp()
        val sourcePrincipal = AuthDbFixture.seedUser(sourceApp)
        val identity = requireNotNull(AuthDbFixture.principalById(sourcePrincipal)?.identityId)
        val target = AuthDbFixture.seedApp().let { AuthorityTarget(it, AuthDbFixture.seedTenant(it)) }
        val targetPrincipal = AuthDbFixture.seedUserPrincipalForIdentity(identity, target.appId, target.tenantId)
        val session = runtime.sessionLifecycle.createSession(sourcePrincipal, sourceApp)
        val token = runtime.jwt.minter.mintAccessToken(sourcePrincipal, sourceApp, emptyList(), roles = listOf("superadmin"),
            identityId = identity, sessionId = session.sessionId)
        AuthDbFixture.grantPermissions(targetPrincipal, target.appId, emptyList(), "superadmin")
        transaction { PrincipalRoles.update({ PrincipalRoles.principalId eq UUID.fromString(targetPrincipal) }) {
            it[PrincipalRoles.tenantId] = Tenants.entityId(UUID.fromString(target.tenantId))
        } }
        return Fixture(runtime, sourceApp, sourcePrincipal, identity, target, targetPrincipal, session, token)
    }

    private class Fixture(
        val runtime: AuthRuntimeGraph,
        val sourceApp: String,
        val sourcePrincipal: String,
        val identity: String,
        val target: AuthorityTarget,
        val targetPrincipal: String,
        val session: NewSession,
        val token: String,
    ) {
        fun grants() = AuthorityGrantsRequest(sourceApp, headers = bearer(token))
        fun resolve(permission: String = "data:query") = AuthorityResolveRequest(sourceApp, target, permission, headers = bearer(token))
    }

}

private fun bearer(token: String) = mutableMapOf("Authorization" to "Bearer $token")
