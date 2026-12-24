package dev.shibasis.reaktor.hitl

import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.hitl.api.CancelChallenge
import dev.shibasis.reaktor.hitl.api.ClaimChallenge
import dev.shibasis.reaktor.hitl.api.ListChallenges
import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.ReadCode
import dev.shibasis.reaktor.hitl.api.RelayCode
import dev.shibasis.reaktor.hitl.api.ResolveChallenge
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengeLifecycle
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.OtpChannel
import dev.shibasis.reaktor.hitl.model.OtpSignalMessage
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.model.TakeoverReason
import dev.shibasis.reaktor.hitl.otp.OtpMatcher
import dev.shibasis.reaktor.hitl.service.ChallengeGate
import dev.shibasis.reaktor.hitl.service.ChallengeServer
import dev.shibasis.reaktor.hitl.service.Operator
import dev.shibasis.reaktor.hitl.store.ChallengeStore
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.over
import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChallengeLifecycleAndOtpTest {
    @Test
    fun `challenge lifecycle state machine is valid`() {
        ChallengeLifecycle.assertValid()
        assertEquals(
            ChallengePhase.Notified,
            ChallengeLifecycle.next(ChallengePhase.Pending, ChallengeLifecycle.notify),
        )
        assertEquals(
            ChallengePhase.Claimed,
            ChallengeLifecycle.next(ChallengePhase.Notified, ChallengeLifecycle.claim),
        )
        assertEquals(
            ChallengePhase.Resolved,
            ChallengeLifecycle.next(ChallengePhase.Claimed, ChallengeLifecycle.resolve),
        )
        assertNull(ChallengeLifecycle.next(ChallengePhase.Resolved, ChallengeLifecycle.cancel))
    }

    @Test
    fun `otp matcher extracts matching portal otp and skips amounts and disallowed apps`() {
        val channel = OtpChannel(senderPatterns = listOf("GSTN", "TAX"))
        val blocked = OtpSignalMessage(
            app = "com.example.untrusted",
            sender = "GSTN",
            text = "Your OTP is 492817",
            receivedAtMillis = 1000L,
        )
        assertNull(OtpMatcher.extract(blocked, channel))

        val valid = OtpSignalMessage(
            app = "com.google.android.apps.messaging",
            sender = "AD-GSTN-S",
            text = "Fee ₹1800 pending. Use OTP 492817 to verify login on 2026-11-30.",
            receivedAtMillis = 2000L,
        )
        val matched = OtpMatcher.extract(valid, channel)
        assertNotNull(matched)
        assertEquals("492817", matched.code)
        assertEquals(100, matched.confidence)
    }

    @Test
    fun `challenge server relays ephemeral otp, wakes workflow, and erases on consume or expiry`() = runTest {
        var now = 10_000L
        var actor = Operator("ca-1", "Advisor", "advisor", canResolve = false)
        val pushed = mutableListOf<Challenge>()
        val settled = mutableListOf<SettlementReceipt>()
        val store = ChallengeStore(MemoryObjectDatabase())
        val server = ChallengeServer(
            store = store,
            gate = ChallengeGate { actor },
            pushDispatch = { pushed += it },
            signalSink = { settled += it },
            clock = { now },
        )
        val client = dev.shibasis.reaktor.hitl.api.ChallengeService() over LocalLink(server)

        val opened = client.open(
            OpenChallenge(
                kind = ChallengeKind.OtpRelay,
                title = "Portal login OTP",
                summary = "Verify login for monthly filing",
                portalId = "tax-portal",
                workflowRunId = "run-1",
                workflowStepKey = "step-otp",
            ),
        )
        assertEquals(ChallengePhase.Notified, opened.phase)
        assertEquals(1, pushed.size)

        actor = Operator("dir-1", "Director", "director", canResolve = true)
        val claimed = client.claim(ClaimChallenge(opened.id))
        assertEquals(ChallengePhase.Claimed, claimed.phase)

        val relayed = client.relayCode(RelayCode(opened.id, "739104", "Verified SMS"))
        assertEquals(ChallengePhase.Resolved, relayed.phase)
        assertTrue(relayed.hasEphemeralCode)
        assertEquals(listOf(SettlementReceipt.of(relayed)), settled)
        assertEquals("run-1", settled.single().workflowRunId)

        actor = Operator("ca-1", "Advisor", "advisor", canResolve = false)
        val revealed = client.readCode(ReadCode(opened.id, consume = true))
        assertEquals("739104", revealed.code)
        assertEquals(180, revealed.secondsLeft)

        assertFailsWith<Rejected> { client.readCode(ReadCode(opened.id)) }
        assertTrue(client.list(ListChallenges(includeClosed = false)).challenges.isEmpty())
        val consumed = assertNotNull(store.find(opened.id))
        assertEquals(relayed.revision + 1, consumed.revision)
        assertEquals(SettlementReceipt.of(relayed), SettlementReceipt.of(consumed))
        assertTrue(server.expireDue(now).isEmpty())
        assertEquals(1, settled.size)
    }

    @Test
    fun `human takeover challenge resolves cleanly and expires if ignored`() = runTest {
        var now = 50_000L
        val actor = Operator("dir-1", "Director", "director", canResolve = true)
        val store = ChallengeStore(MemoryObjectDatabase())
        val server = ChallengeServer(
            store = store,
            gate = ChallengeGate { actor },
            clock = { now },
        )
        val client = dev.shibasis.reaktor.hitl.api.ChallengeService() over LocalLink(server)

        val takeover = client.open(
            OpenChallenge(
                kind = ChallengeKind.HumanTakeover,
                title = "Complete portal verification",
                takeoverReason = TakeoverReason.Captcha,
                portalUrl = "https://example.gov.in/login",
                ttlMillis = 60_000L,
            ),
        )
        val resolved = client.resolve(ResolveChallenge(takeover.id, "Completed in portal window"))
        assertEquals(ChallengePhase.Resolved, resolved.phase)

        val expiring = client.open(
            OpenChallenge(
                kind = ChallengeKind.Approval,
                title = "Approve statutory challan",
                ttlMillis = 30_000L,
            ),
        )
        now += 35_000L
        assertEquals(expiring, client.list(ListChallenges()).challenges.single())
        assertEquals(ChallengePhase.Expired, server.expireDue(now).single().phase)
        val openList = client.list(ListChallenges(includeClosed = false)).challenges
        assertFalse(openList.any { it.id == expiring.id })
        val allList = client.list(ListChallenges(includeClosed = true)).challenges
        assertEquals(ChallengePhase.Expired, allList.first { it.id == expiring.id }.phase)

        val cancelled = client.open(OpenChallenge(ChallengeKind.Decision, "Confirm quarter choice"))
        assertEquals(ChallengePhase.Cancelled, client.cancel(CancelChallenge(cancelled.id, "Superseded")).phase)
    }
}
