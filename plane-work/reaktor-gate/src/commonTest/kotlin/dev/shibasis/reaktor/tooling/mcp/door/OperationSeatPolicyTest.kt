package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.operation.Access
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class OperationSeatPolicyTest {
    private val binding = "reviewed-binding"
    private val attestation = PresenceAttestation("person", "key", binding, "nonce", "signature", 100)
    private val click = CallerProof.LocalUserClick("person", binding, "event")
    private val hardware = listOf(
        CallerProof.DesktopTouchId(attestation),
        CallerProof.MobileBiometric(MobileBiometricKind.FaceId, attestation),
        CallerProof.MobileBiometric(MobileBiometricKind.TouchId, attestation),
    )
    private val verifier = PresenceVerifier { proof, digest -> proof in hardware && digest == binding }

    @Test
    fun trustedLocalAgentsUseFullAccessForEveryOrdinaryEffect() = runTest {
        for (agent in TrustedLocalAgent.entries) {
            val seat = OperationSeatPolicy.forLocal(agent)
            assertEquals(SeatMode.FullAccess, seat.mode)
            for (effect in SafetyClass.entries) {
                assertEquals(Access.Allowed, seat.authorize(GateRequest(effect, binding, ProductionAction.Ordinary)))
            }
        }
    }

    @Test
    fun eachRedListActionRequiresBoundVerifiedHardwareInEverySeatMode() = runTest {
        val actions = ProductionAction.entries - ProductionAction.Ordinary
        assertEquals(8, actions.size)
        val claims = listOf(CallerProof.UnsignedAgent, click, hardware.first())
        for (mode in SeatMode.entries) {
            val seat = OperationSeatPolicy(mode)
            for (action in actions) {
                val request = GateRequest(SafetyClass.ReadOnly, binding, action)
                for (proof in claims) assertEquals(Access.Ask, seat.authorize(request, proof))
                for (proof in hardware) assertEquals(Access.Allowed, seat.authorize(request, proof, verifier))
                assertEquals(Access.Ask, seat.authorize(request, click, PresenceVerifier { _, _ -> true }))
            }
        }
    }

    @Test
    fun verifiedPresenceRemainsBoundAndCannotOverrideAnOrganizationProhibition() = runTest {
        val request = GateRequest(SafetyClass.SourceWrite, binding, ProductionAction.AppStoreRelease)
        val seat = OperationSeatPolicy.forLocal(TrustedLocalAgent.Codex)
        assertEquals(Access.Ask, seat.authorize(request.copy(bindingDigest = "stale"), hardware.first(), verifier))
        assertEquals(Access.Ask, seat.authorize(request, hardware.first(), PresenceVerifier { _, _ -> false }))
        val org = OperationSeatPolicy(SeatMode.OrganizationPolicy, prohibited = setOf(SafetyClass.SourceWrite))
        assertEquals(Access.Refused, org.authorize(request, hardware.first(), verifier))
    }

    @Test
    fun optInGuardedSeatsCanRequestAnOrdinaryLocalApproval() = runTest {
        val seat = OperationSeatPolicy.forLocal(TrustedLocalAgent.Claude, SeatMode.Guarded)
        val request = GateRequest(SafetyClass.SourceWrite, binding, ProductionAction.Ordinary)
        val local = PresenceVerifier { proof, digest -> proof == click && digest == binding }
        assertEquals(Access.Ask, seat.authorize(request))
        assertEquals(Access.Allowed, seat.authorize(request, click, local))
    }
}
