package dev.shibasis.reaktor.google.connect

import dev.shibasis.reaktor.service.contract.McpExposure
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectSecurityCatalogTest {
    private val sealer = GrantSealer("0123456789abcdef0123456789abcdef0123456789abcdef")

    @Test
    fun pkceS256MatchesRfc7636VectorAndRedactsVerifier() {
        runBlocking {
            val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
            val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
            val pair = PkceS256.fromVerifier(verifier)
            assertEquals(expectedChallenge, pair.challenge)
            assertEquals("S256", pair.method)
            assertTrue(PkceS256.verify(verifier, expectedChallenge))
            assertFalse(PkceS256.verify(verifier, "wrong-challenge-000000000000000000000000000"))
            assertFalse(verifier in pair.toString())

            val generated = PkceS256.generate()
            assertTrue(PkceS256.verify(generated.verifier, generated.challenge))
            assertFailsWith<IllegalArgumentException> { PkceS256.fromVerifier("too-short") }
        }
    }

    @Test
    fun sealedCapabilityVaultBindsGrantsToExactSubjectAndRejectsTampering() {
        runBlocking {
            val vault = SealedCapabilityVault(sealer)
            val alice = GrantKey("workspace-a", "user:alice")
            val bob = GrantKey("workspace-a", "user:bob")
            val grant = SubjectCapabilityGrant(
                service = alice.service,
                subject = alice.subject,
                grantedOperations = setOf("calendar/events.list"),
                grantedScopes = setOf("https://www.googleapis.com/auth/calendar.readonly"),
                issuedAtMillis = 1_000L,
                expiresAtMillis = 5_000L,
            )
            val sealed = vault.seal(grant)
            assertEquals(grant, vault.open(alice, sealed))
            assertNull(vault.open(bob, sealed))
            assertNull(vault.open(alice, sealed.dropLast(2) + "AA"))

            val admitted = vault.authorize(
                subject = alice,
                sealedToken = sealed,
                operationKey = "calendar/events.list",
                requiredScopes = setOf("https://www.googleapis.com/auth/calendar.readonly"),
                nowMillis = 2_000L,
            )
            assertIs<CapabilityAccess.Admitted>(admitted)

            val crossSubject = vault.authorize(
                subject = bob,
                sealedToken = sealed,
                operationKey = "calendar/events.list",
                requiredScopes = setOf("https://www.googleapis.com/auth/calendar.readonly"),
                nowMillis = 2_000L,
            )
            assertEquals("invalid_grant", assertIs<CapabilityAccess.Denied>(crossSubject).code)

            val expired = vault.authorize(
                subject = alice,
                sealedToken = sealed,
                operationKey = "calendar/events.list",
                requiredScopes = setOf("https://www.googleapis.com/auth/calendar.readonly"),
                nowMillis = 6_000L,
            )
            assertEquals("expired", assertIs<CapabilityAccess.Denied>(expired).code)
        }
    }

    @Test
    fun connectMcpCatalogEnforcesAllowListScopesAndExposureCeilings() {
        assertTrue(ConnectMcpCatalog.isAllowed("calendar", "events.list"))
        assertFalse(ConnectMcpCatalog.isAllowed("drive", "permissions.create"))
        assertFalse(ConnectMcpCatalog.isAllowed("gmail", "messages.modify"))

        val grant = SubjectCapabilityGrant(
            service = "workspace-a",
            subject = "user:alice",
            grantedOperations = setOf("calendar/events.list", "calendar/events.delete"),
            grantedScopes = setOf("https://www.googleapis.com/auth/calendar"),
            issuedAtMillis = 1_000L,
            expiresAtMillis = 5_000L,
        )

        val readOnlyTools = ConnectMcpCatalog.filterForGrant(grant, nowMillis = 2_000L, maxExposure = McpExposure.Read)
        assertEquals(listOf("google.calendar.events.list"), readOnlyTools.map { it.toolName })

        val readOk = ConnectMcpCatalog.evaluateInvocation(
            toolName = "google.calendar.events.list",
            grant = grant,
            nowMillis = 2_000L,
            maxExposure = McpExposure.Read,
        )
        assertIs<CapabilityAccess.Admitted>(readOk)

        val deleteBlockedAtRead = ConnectMcpCatalog.evaluateInvocation(
            toolName = "google.calendar.events.delete",
            grant = grant,
            nowMillis = 2_000L,
            maxExposure = McpExposure.Read,
        )
        assertEquals("exposure_exceeded", assertIs<CapabilityAccess.Denied>(deleteBlockedAtRead).code)

        val deleteConfirmed = ConnectMcpCatalog.evaluateInvocation(
            toolName = "google.calendar.events.delete",
            grant = grant,
            nowMillis = 2_000L,
            maxExposure = McpExposure.Confirm,
        )
        assertIs<CapabilityAccess.Admitted>(deleteConfirmed)

        val unlisted = ConnectMcpCatalog.evaluateInvocation(
            toolName = "google.drive.permissions.create",
            grant = grant,
            nowMillis = 2_000L,
            maxExposure = McpExposure.Confirm,
        )
        assertEquals("tool_not_allowlisted", assertIs<CapabilityAccess.Denied>(unlisted).code)
    }
}
