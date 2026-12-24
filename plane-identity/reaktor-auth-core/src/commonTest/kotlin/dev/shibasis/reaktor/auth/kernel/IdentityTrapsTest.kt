package dev.shibasis.reaktor.auth.kernel

import dev.shibasis.reaktor.auth.fga.FgaDigest
import dev.shibasis.reaktor.auth.fga.Sha256Digest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Adversarial security tests closing Traps 1, 2, 3, and 5 at the auth-core kernel boundary.
 */
class IdentityTrapsTest {
    private fun context(
        permissions: Set<String> = emptySet(),
        kind: PrincipalKind = PrincipalKind.USER,
        resource: ResourceRef? = null,
        delegation: Delegation? = null,
        claims: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ) = AuthContext(
        principal = PrincipalRef("principal-1", kind),
        appId = "app-1",
        tenantId = "tenant-1",
        contextId = "ctx-1",
        audience = "svc-a",
        permissions = permissions.map { PermissionRef(name = it) }.toSet(),
        method = AuthMethod.ACCESS_TOKEN,
        delegation = delegation,
        claims = kotlinx.serialization.json.JsonObject(claims),
        resource = resource,
    )

    @Test
    fun trap1WildcardReadNeverEscalatesToWriteAdminOrEverything() {
        val reader = context(permissions = setOf("*:read"))
        assertIs<AuthDecision.Allow>(LocalAuthorizer.authorize(reader, permits("files:read")))
        assertIs<AuthDecision.Allow>(LocalAuthorizer.authorize(reader, permits("billing:read@env:prod")))
        assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(reader, permits("files:write")))
        assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(reader, permits("files:admin")))
        assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(reader, permits("files:*")))
        assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(reader, permits("*")))

        val parsed = Capability.parse("*:read")!!
        assertEquals("*:read", parsed.toString())
        assertFalse(parsed.implies(Capability("files", "write")))
        assertFalse(parsed.implies(Capability("*", "*")))

        val ceiling = CredentialCeiling(scopes = setOf("*:read"))
        assertFalse(ceiling.unbounded)
        assertTrue(ceiling.covers("db:read"))
        assertFalse(ceiling.covers("db:write"))
        assertFalse(ceiling.covers("db:admin"))
        assertFalse(ceiling.covers("*"))
    }

    @Test
    fun trap2ResourceRefTypeAndIdAreEnforcedNeverSilentNoOp() {
        val unbound = context(permissions = setOf("vault:read"))
        val target = ResourceRef(type = "secret_vault", id = "vault-99")
        assertEquals(
            AuthDenyReason.RESOURCE_DENIED,
            assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(unbound, permits("vault:read").on(target))).reason,
        )

        val wrongType = context(
            permissions = setOf("vault:read"),
            resource = ResourceRef(type = "public_note", id = "vault-99"),
        )
        assertEquals(
            AuthDenyReason.RESOURCE_DENIED,
            assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(wrongType, permits("vault:read").on(target))).reason,
        )

        val wrongId = context(
            permissions = setOf("vault:read"),
            resource = ResourceRef(type = "secret_vault", id = "vault-1"),
        )
        assertEquals(
            AuthDenyReason.RESOURCE_DENIED,
            assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(wrongId, permits("vault:read").on(target))).reason,
        )

        val collectionWide = ResourceRef(type = "secret_vault", id = null)
        val collectionDeny = assertIs<AuthDecision.Deny>(
            LocalAuthorizer.authorize(wrongId, permits("vault:read").on(collectionWide)),
        )
        assertEquals(AuthDenyReason.RESOURCE_DENIED, collectionDeny.reason)

        val exactMatch = context(
            permissions = setOf("vault:read"),
            resource = ResourceRef(type = "secret_vault", id = "vault-99"),
        )
        assertIs<AuthDecision.Allow>(LocalAuthorizer.authorize(exactMatch, permits("vault:read").on(target)))

        val claimBound = context(
            permissions = setOf("vault:read"),
            claims = mapOf(
                "resource_type" to JsonPrimitive("secret_vault"),
                "resource_id" to JsonPrimitive("vault-99"),
            ),
        )
        assertIs<AuthDecision.Allow>(LocalAuthorizer.authorize(claimBound, permits("vault:read").on(target)))
        val otherVault = ResourceRef(type = "secret_vault", id = "other")
        assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(claimBound, permits("vault:read").on(otherVault)))
    }

    @Test
    fun trap3NestedActChainDepthCeilingAndMonotoneNarrowingAndPrincipalKinds() {
        val hop1 = ActorClaim("svc:1", PrincipalKind.SERVICE)
        val hop2 = hop1.nest(PrincipalRef("agent:2", PrincipalKind.AGENT))
        val hop3 = hop2.nest(PrincipalRef("device:3", PrincipalKind.DEVICE))
        val hop4 = hop3.nest(PrincipalRef("svc:4", PrincipalKind.SERVICE))
        assertEquals(4, hop4.depth())
        assertFailsWith<IllegalArgumentException> { hop4.nest(PrincipalRef("svc:5", PrincipalKind.SERVICE)) }

        val validDelegated = context(
            permissions = setOf("jobs:read"),
            kind = PrincipalKind.AGENT,
            delegation = Delegation(PrincipalRef("svc:4", PrincipalKind.SERVICE), chain = hop4.chain()),
            claims = mapOf("act" to hop4.toJsonObject()),
        )
        assertIs<AuthDecision.Allow>(
            LocalAuthorizer.authorize(validDelegated, permits("jobs:read").forAgents().allowDelegatedActor()),
        )
        assertIs<AuthDecision.Deny>(
            LocalAuthorizer.authorize(validDelegated, permits("jobs:read").forUsers().allowDelegatedActor()),
        )

        val tooDeep = validDelegated.copy(
            delegation = Delegation(
                PrincipalRef("svc:5", PrincipalKind.SERVICE),
                chain = listOf(
                    PrincipalRef("svc:5", PrincipalKind.SERVICE),
                    PrincipalRef("svc:4", PrincipalKind.SERVICE),
                    PrincipalRef("device:3", PrincipalKind.DEVICE),
                    PrincipalRef("agent:2", PrincipalKind.AGENT),
                    PrincipalRef("svc:1", PrincipalKind.SERVICE),
                ),
            ),
        )
        assertEquals(
            AuthDenyReason.DELEGATION_DENIED,
            assertIs<AuthDecision.Deny>(
                LocalAuthorizer.authorize(tooDeep, permits("jobs:read").forAgents().allowDelegatedActor()),
            ).reason,
        )

        val deviceContext = context(permissions = setOf("device:sync"), kind = PrincipalKind.DEVICE)
        assertIs<AuthDecision.Allow>(LocalAuthorizer.authorize(deviceContext, permits("device:sync").forDevices()))
        assertIs<AuthDecision.Deny>(LocalAuthorizer.authorize(deviceContext, permits("device:sync").forUsers()))

        val parent = CredentialCeiling(scopes = setOf("*:read@env:prod"))
        val child = CredentialCeiling(scopes = setOf("data:write", "billing:admin@env:dev"))
        val narrowed = parent.narrow(child)
        assertTrue(narrowed.covers("data:read@env:prod"))
        assertFalse(narrowed.covers("data:write@env:prod"))
        assertFalse(narrowed.covers("data:read"))
        assertFalse(narrowed.covers("billing:read@env:dev"))
    }

    @Test
    fun trap5PolicyDigestUsesSha256NotFnvAndNoProductDefault() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256Digest.digestHex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256Digest.digestHex("abc".encodeToByteArray()),
        )
        val digest = FgaDigest.of(listOf("model", "tuple-a"))
        assertEquals(64, digest.length, "SHA-256 digest must be 64 lowercase hex characters")
        assertEquals(Sha256Digest.digestHex("model\ntuple-a\n".encodeToByteArray()), digest)
        assertEquals("reaktor-mcp", AuthDefaults.DEFAULT_AUDIENCE)
    }
}
