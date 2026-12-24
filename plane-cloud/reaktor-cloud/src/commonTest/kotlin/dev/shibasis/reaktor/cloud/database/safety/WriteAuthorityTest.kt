package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.Delegation
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.auth.kernel.RoleRef
import dev.shibasis.reaktor.cloud.database.heimdall.AuthWriteAuthority
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WriteAuthorityTest {
    private val roles = setOf(AuthWriteAuthority.ROLES)
    private val change = setOf(AuthWriteAuthority.ROLES, AuthWriteAuthority.GRANTS)

    private fun context(
        permissions: Set<String> = emptySet(),
        superadmin: Boolean = false,
        tenant: String? = "tenant-1",
        kind: PrincipalKind = PrincipalKind.USER,
        ceiling: List<String>? = null,
        delegation: Delegation? = null,
    ) = AuthContext(
        principal = PrincipalRef("operator-1", kind),
        appId = "reaktor",
        tenantId = tenant,
        audience = "hangar",
        permissions = permissions.map { PermissionRef(name = it) }.toSet(),
        roles = if (superadmin) setOf(RoleRef(name = "superadmin")) else emptySet(),
        method = AuthMethod.ACCESS_TOKEN,
        delegation = delegation,
        claims = ceiling?.let(::ceilingClaim) ?: buildJsonObject {},
    )

    private fun ceilingClaim(scopes: List<String>) = buildJsonObject {
        put(
            CredentialCeiling.Claim,
            buildJsonObject {
                put("version", CredentialCeiling.Version)
                putJsonArray("scopes") { scopes.forEach { add(it) } }
            },
        )
    }

    private fun production(context: AuthContext?, authorities: Set<String> = change) =
        WriteAuthority.refusal(context, authorities, WriteEnvironment.Production)

    @Test
    fun outsideProductionTheAdmittedIdentityAnswersForTheChange() {
        assertNull(WriteAuthority.refusal(null, change, WriteEnvironment.NonProduction))
        assertNull(WriteAuthority.refusal(null, change, WriteEnvironment.Local))
    }

    @Test
    fun aProductionChangeNeedsASignedInCallerHoldingEveryAuthorityItNames() {
        assertTrue("Sign in" in production(null).orEmpty())
        val partial = assertNotNull(production(context(permissions = roles)))
        assertTrue(AuthWriteAuthority.GRANTS in partial && AuthWriteAuthority.ROLES !in partial, partial)
        assertNull(production(context(permissions = change)))
        assertNotNull(production(context(permissions = change), authorities = emptySet()))
    }

    @Test
    fun wildcardReadsNeverStandInForAWrite() {
        assertNotNull(production(context(permissions = setOf("*:read", "auth:read")), authorities = roles))
    }

    @Test
    fun superadminCountsOnlyInItsTenantWithinItsCeilingAndNeverThroughDelegation() {
        assertNull(production(context(superadmin = true)))
        assertNotNull(production(context(superadmin = true, tenant = null)))
        assertNotNull(production(context(superadmin = true, ceiling = listOf("auth:read"))))
        assertNull(production(context(superadmin = true, ceiling = change.toList())))
        val actor = PrincipalRef("agent-7", PrincipalKind.AGENT)
        assertNotNull(production(context(permissions = change, delegation = Delegation(actor))))
        assertNotNull(production(context(superadmin = true, delegation = Delegation(actor))))
    }

    @Test
    fun agentsCannotChangeProductionHeimdallOnTheirOwn() {
        assertNotNull(production(context(permissions = change, kind = PrincipalKind.AGENT)))
        assertNotNull(production(context(superadmin = true, kind = PrincipalKind.AGENT)))
        assertNull(production(context(permissions = change, kind = PrincipalKind.SERVICE)))
    }
}
