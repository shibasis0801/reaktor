package dev.shibasis.reaktor.hitl

import dev.shibasis.reaktor.hitl.api.CancelChallenge
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.api.ResolveChallenge
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.model.WakeLifecycle
import dev.shibasis.reaktor.hitl.model.WakePhase
import dev.shibasis.reaktor.hitl.service.Operator
import dev.shibasis.reaktor.hitl.store.ChallengeWakes
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChallengeReceiptTest {
    @Test
    fun wakeLifecycleIsValidAndEveryClaimHasATimedWayBack() {
        val exploration = WakeLifecycle.assertValid()
        assertEquals(
            listOf(WakeLifecycle.claim, WakeLifecycle.acknowledge),
            exploration.shortestPath(WakePhase.Delivered)?.map { it.move },
        )
        assertEquals(60_000.0, WakeLifecycle.lapse.afterMillis)
    }

    @Test
    fun aLostReplyRetriesIntoTheSameAuthoritativeSettlement() = runTest {
        val fixture = ChallengeFixture()
        val opened = fixture.open()
        fixture.actor = fixture.reviewer
        val request = ResolveChallenge(opened.id, expectedRevision = opened.revision)
        val resolved = fixture.client.resolve(request)
        assertEquals(opened.revision + 1, resolved.settledRevision)
        assertEquals(resolved, fixture.client.resolve(request))
        assertEquals(listOf(SettlementReceipt.of(resolved)), fixture.settlements)

        val declined = assertFailsWith<Rejected> {
            fixture.client.decline(CancelChallenge(opened.id, expectedRevision = opened.revision))
        }
        val conflict = Problem.RevisionConflict(opened.id, opened.revision, resolved.revision)
        assertEquals(conflict, declined.problemAs<Problem>())
        fixture.actor = Operator("other", "Other", "reviewer")
        assertEquals(409, assertFailsWith<Rejected> { fixture.client.resolve(request) }.status)
        assertEquals(1, fixture.settlements.size)
    }

    @Test
    fun aResolveStandsWhenItsWakeFailsAndTheTimerDeliversItOnce() = runTest {
        var engineDown = true
        val fixture = ChallengeFixture(signal = { if (engineDown) error("Workflow engine is down") })
        val opened = fixture.open()
        fixture.actor = fixture.reviewer
        val resolved = fixture.client.resolve(ResolveChallenge(opened.id, expectedRevision = opened.revision))
        assertEquals(ChallengePhase.Resolved, resolved.phase)
        assertEquals(WakePhase.Pending, fixture.store.wakes.find(opened.id)?.phase)

        engineDown = false
        fixture.server.expireDue()
        fixture.server.expireDue()
        assertEquals(WakePhase.Delivered, fixture.store.wakes.find(opened.id)?.phase)
        assertEquals(List(2) { SettlementReceipt.of(resolved) }, fixture.settlements)
    }

    @Test
    fun aWakeHeldByAStoppedHostIsDeliveredOnceAfterItsClaimLapses() = runTest {
        val fixture = ChallengeFixture()
        val settled = fixture.settleBehindTheServer(fixture.open(), ChallengePhase.Resolved)
        val receipt = assertNotNull(SettlementReceipt.of(settled))
        val wakes = fixture.store.wakes
        val held = assertNotNull(wakes.claim(assertNotNull(wakes.open(receipt)), now = 0))

        fixture.server.expireDue(now = 59_999)
        assertTrue(fixture.settlements.isEmpty())
        fixture.server.expireDue(now = 60_000)
        assertEquals(listOf(receipt), fixture.settlements)
        assertEquals(WakePhase.Delivered, wakes.find(settled.id)?.phase)
        assertFalse(wakes.acknowledge(held))
        fixture.server.expireDue(now = 120_000)
        assertEquals(1, fixture.settlements.size)
    }

    @Test
    fun aSettlementWhoseWakeWasNeverRecordedIsWokenOnceAndLegacyRowsNever() = runTest {
        val fixture = ChallengeFixture()
        val legacy = fixture.open()
        val unsealed = legacy.copy(phase = ChallengePhase.Resolved, revision = legacy.revision + 1)
        fixture.store.compareAndSet(legacy, legacy.revision, unsealed)
        val crashed = fixture.settleBehindTheServer(fixture.open(), ChallengePhase.Declined)

        assertTrue(fixture.server.expireDue().isEmpty())
        assertEquals(listOf(SettlementReceipt.of(crashed)), fixture.settlements)
        assertNull(fixture.store.wakes.find(legacy.id))
        fixture.server.expireDue()
        assertEquals(1, fixture.settlements.size)
    }

    @Test
    fun twoHostsClaimingOnePendingReceiptLeaveOneClaimant() = runTest {
        val fixture = ChallengeFixture()
        val settled = fixture.settleBehindTheServer(fixture.open(), ChallengePhase.Cancelled)
        val pending = assertNotNull(fixture.store.wakes.open(assertNotNull(SettlementReceipt.of(settled))))
        val hosts = listOf(fixture.store.wakes, ChallengeWakes(fixture.database))
        assertEquals(1, hosts.mapNotNull { it.claim(pending, now = 0) }.size)
        assertEquals(WakePhase.Claimed, fixture.store.wakes.find(settled.id)?.phase)
    }

    @Test
    fun aRedeliveryRacingTheFirstWakeLeavesOneDelivery() = runTest {
        val release = CompletableDeferred<Unit>()
        val fixture = ChallengeFixture(signal = { release.await() })
        val opened = fixture.open()
        fixture.actor = fixture.reviewer
        val request = ResolveChallenge(opened.id, expectedRevision = opened.revision)
        val resolving = async { fixture.client.resolve(request) }
        while (fixture.settlements.isEmpty()) yield()

        assertTrue(fixture.server.expireDue().isEmpty())
        release.complete(Unit)
        val resolved = resolving.await()
        assertEquals(listOf(SettlementReceipt.of(resolved)), fixture.settlements)
        assertEquals(WakePhase.Delivered, fixture.store.wakes.find(opened.id)?.phase)
    }
}

private suspend fun ChallengeFixture.settleBehindTheServer(current: Challenge, phase: ChallengePhase): Challenge {
    val revision = current.revision + 1
    val settled = current.copy(phase = phase, revision = revision, settledRevision = revision, resolvedAtMillis = now)
    return store.compareAndSet(current, current.revision, settled)
}
