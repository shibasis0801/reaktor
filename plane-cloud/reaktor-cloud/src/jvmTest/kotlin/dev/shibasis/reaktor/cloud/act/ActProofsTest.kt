package dev.shibasis.reaktor.cloud.act

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.operation.Invocation
import dev.shibasis.reaktor.tooling.operation.OperationCall
import dev.shibasis.reaktor.tooling.operation.OperationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ActProofsTest {
    private val scope = ActScope("workspace", "kubernetes", "cluster/kubeconfig", "cluster/kubeconfig", listOf("cloud:rollback:write"))

    private fun call(seat: String = "hangar", principal: String? = null, proof: CallerProof = CallerProof.UnsignedAgent) =
        OperationCall(Invocation(OperationId("cloud.rollback.apply"), caller = CallCaller(seat, principal = principal), requestId = "r1"),
            verifiedProof = proof)

    @Test fun theDigestNamesTheActNotTheMomentItWasRecorded() {
        val first = call().prove("k8s:dev/Deployment/api", "plan-a", scope, nowMillis = 1)
        val later = call().prove("k8s:dev/Deployment/api", "plan-a", scope, nowMillis = 2)
        assertEquals(first.operationDigest, later.operationDigest)
        assertEquals(64, first.operationDigest.length)
        assertEquals(first.operationDigest, ActProofs.digest(first.copy(operationDigest = "", recordedAtMillis = 0)))
        assertEquals("cloud.rollback.apply", first.operation)
        assertEquals("r1", first.requestId)
    }

    @Test fun anotherPlanTenantOrCallerIsAnotherAct() {
        val base = call().prove("k8s:dev/Deployment/api", "plan-a", scope).operationDigest
        assertNotEquals(base, call().prove("k8s:dev/Deployment/api", "plan-b", scope).operationDigest)
        assertNotEquals(base, call().prove("k8s:dev/Deployment/api", "plan-a", scope.copy(tenant = "team-a")).operationDigest)
        assertNotEquals(base, call(seat = "codex").prove("k8s:dev/Deployment/api", "plan-a", scope).operationDigest)
        assertNotEquals(base, call().prove("k8s:dev/Deployment/web", "plan-a", scope).operationDigest)
    }

    @Test fun aVerifiedClickSuppliesThePrincipalAndItsBinding() {
        val clicked = call(proof = CallerProof.LocalUserClick("owner", "binding-1", "event-1")).prove("radar:9280", "tunnel", scope)
        assertEquals("LocalUserClick", clicked.proofOrigin)
        assertEquals("owner", clicked.callerPrincipal)
        assertEquals("binding-1", clicked.proofBindingDigest)
        val unsigned = call().prove("radar:9280", "tunnel", scope)
        assertEquals("UnsignedAgent", unsigned.proofOrigin)
        assertNull(unsigned.callerPrincipal)
        assertEquals("seat-principal", call(principal = "seat-principal").prove("radar:9280", "tunnel", scope).callerPrincipal)
    }

    @Test fun tenantsDefaultProductFreeAndRefuseMalformedNames() {
        assertEquals(ActProofs.ProductFreeTenant, ActProofs.tenant(null))
        assertEquals("team-a", ActProofs.tenant(" team-a "))
        assertFailsWith<IllegalArgumentException> { ActProofs.tenant("../other") }
        assertFailsWith<IllegalArgumentException> { call().prove("radar:9280", "tunnel", scope.copy(tenant = "")) }
    }
}
