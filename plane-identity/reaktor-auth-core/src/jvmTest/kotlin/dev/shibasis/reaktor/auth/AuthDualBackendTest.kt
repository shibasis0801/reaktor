package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.fga.Sha256Digest
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.ResourceRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthDualBackendTest {
    private val pure: AuthPolicyEngine = AuthPolicyEngine.select(AuthKernelBackend.PureKotlin)

    private fun activeBackends(): List<AuthPolicyEngine> {
        val auto = AuthPolicyEngine.select()
        if (System.getProperty("reaktor.auth.library") != null) {
            assertEquals(AuthKernelBackend.NativeCpp, auto.backend)
        }
        return if (auto.backend == AuthKernelBackend.NativeCpp) {
            listOf(pure, AuthPolicyEngine.select(AuthKernelBackend.NativeCpp))
        } else {
            listOf(pure)
        }
    }

    @Test
    fun pureKotlinBackendAlwaysSelectableAndMatchesTrap1WildcardLattice() {
        assertEquals(AuthKernelBackend.PureKotlin, pure.backend)
        val pairs = listOf(
            "*:read" to "billing:read",
            "*:read" to "billing:write",
            "*:read" to "billing:admin",
            "*:read" to "*",
            "*:read" to "*:*",
            "*:*" to "billing:admin@env:prod",
            "data:write@env:dev" to "data:read@env:dev/store:main",
            "data:write@env:dev/store:main" to "data:read@env:dev",
        )
        for (engine in activeBackends()) {
            for ((held, req) in pairs) {
                assertEquals(pure.capabilityCovers(held, req), engine.capabilityCovers(held, req), "$held -> $req")
                assertEquals(pure.capabilityMeet(held, req), engine.capabilityMeet(held, req), "meet($held, $req)")
            }
            assertFalse(engine.capabilityCovers("*:read", "billing:write"))
            assertFalse(engine.capabilityCovers("*:read", "billing:admin"))
            assertFalse(engine.capabilityCovers("*:read", "*"))
        }
    }

    @Test
    fun dualBackendsAgreeOnTrap2ResourceMatchingAndCeilingNarrowing() {
        val parent = setOf("data:write@env:dev", "metrics:read")
        val child = setOf("data:admin@env:dev/store:s1", "billing:admin")
        val queryHit = ResourceMatchQuery(
            boundResources = listOf(ResourceRef("doc", "d-1", "app-a", "t-1")),
            capabilities = emptyList(),
            contextAppId = "app-a",
            contextTenantId = "t-1",
            required = ResourceRef("doc", "d-1", "app-a", "t-1"),
        )
        val queryMiss = queryHit.copy(required = ResourceRef("doc", "d-2", "app-a", "t-1"))
        val queryPath = ResourceMatchQuery(
            boundResources = emptyList(),
            capabilities = listOf("data:read@env:prod/store:s1"),
            contextAppId = "app-a",
            contextTenantId = "t-1",
            required = ResourceRef("store", "s1", "app-a", "t-1"),
        )
        for (engine in activeBackends()) {
            assertEquals(setOf("data:write@env:dev/store:s1"), engine.ceilingNarrow(parent, child))
            assertFalse(engine.ceilingCovers(setOf("*:read"), "billing:write"))
            assertTrue(engine.resourceMatches(queryHit))
            assertFalse(engine.resourceMatches(queryMiss))
            assertTrue(engine.resourceMatches(queryPath))
        }
    }

    @Test
    fun scopeTransportPreservesOpaqueValuesAndUnicodeWhitespace() {
        val scopes = setOf("", "opaque\nvalue", "doc:read@${"a".repeat(1_024)}")
        for (engine in activeBackends()) {
            assertEquals(scopes, engine.ceilingNarrow(setOf("*"), scopes))
            assertFalse(engine.ceilingCovers(setOf("*\u0000:read"), "doc:admin"))
            assertTrue(engine.capabilityCovers("\u2003doc:read\u00a0", "doc:read"))
        }
    }

    @Test
    fun policyDigestUsesSha256OnBothBackends() {
        val canonical = "model\ntuple-a\n".encodeToByteArray()
        for (engine in activeBackends()) {
            val abc = Sha256Digest.toHex(engine.policyDigest("abc".encodeToByteArray()))
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", abc)
            assertEquals(Sha256Digest.digestHex(canonical), Sha256Digest.toHex(engine.policyDigest(canonical)))
        }
    }

    @Test
    fun cyclicExclusionCannotAllowAndTypedObjectsCannotAlias() {
        val rules = listOf(
            FgaEvalRule(1, FgaRewriteKind.DIRECT),
            FgaEvalRule(2, FgaRewriteKind.EXCLUSION, 1, 3),
            FgaEvalRule(3, FgaRewriteKind.COMPUTED, 3),
        )
        val tuples = listOf(FgaEvalTuple(10, 1, FgaSubjectKind.OBJECT, 7, subjectType = 1))
        for (engine in activeBackends()) {
            assertEquals(FgaVerdict.CYCLE, engine.checkFga(rules, tuples, FgaEvalQuery(10, 2, 7, 1)))
            assertEquals(FgaVerdict.DENIED, engine.checkFga(rules, tuples, FgaEvalQuery(10, 1, 7, 2)))
        }
    }

    @Test
    fun dualBackendsAgreeOnTrap3And4DelegationChainAndFgaCycles() {
        val checks = listOf(
            DelegationPolicyCheck(
                3, PrincipalKind.AGENT.ordinal, PrincipalKind.SERVICE.ordinal,
                hasMayAct = true, mayActAllowed = true, mayActMaxDepth = 4,
                audienceMatched = true, parentExpMs = 5_000, nowMs = 1_000, requestedTtlMs = 9_000,
            ),
            DelegationPolicyCheck(
                4, PrincipalKind.AGENT.ordinal, PrincipalKind.SERVICE.ordinal,
                hasMayAct = false, mayActAllowed = false, mayActMaxDepth = 0,
                audienceMatched = true, parentExpMs = 5_000, nowMs = 1_000, requestedTtlMs = 1_000,
            ),
            DelegationPolicyCheck(
                1, PrincipalKind.USER.ordinal, PrincipalKind.AGENT.ordinal,
                hasMayAct = true, mayActAllowed = false, mayActMaxDepth = 4,
                audienceMatched = true, parentExpMs = 5_000, nowMs = 1_000, requestedTtlMs = 1_000,
            ),
            DelegationPolicyCheck(
                1, PrincipalKind.DEVICE.ordinal, PrincipalKind.SERVICE.ordinal,
                hasMayAct = false, mayActAllowed = false, mayActMaxDepth = 0,
                audienceMatched = false, parentExpMs = 5_000, nowMs = 1_000, requestedTtlMs = 1_000,
            ),
            DelegationPolicyCheck(0, 99, PrincipalKind.SERVICE.ordinal, false, false, 0, true, 5_000, 1_000, 1_000),
        )
        val rules = listOf(
            FgaEvalRule(1, FgaRewriteKind.DIRECT),
            FgaEvalRule(2, FgaRewriteKind.COMPUTED, argA = 3),
            FgaEvalRule(3, FgaRewriteKind.COMPUTED, argA = 2),
        )
        val tuples = listOf(FgaEvalTuple(10, 1, FgaSubjectKind.OBJECT, 7, subjectType = 1))
        for (engine in activeBackends()) {
            for (req in checks) {
                assertEquals(pure.checkDelegation(req), engine.checkDelegation(req), "delegation mismatch on $req")
            }
            assertEquals(FgaVerdict.ALLOWED, engine.checkFga(rules, tuples, FgaEvalQuery(10, 1, 7, 1)))
            assertEquals(FgaVerdict.CYCLE, engine.checkFga(rules, tuples, FgaEvalQuery(10, 2, 7, 1)))
        }
    }
}
