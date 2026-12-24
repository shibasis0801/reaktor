package dev.shibasis.reaktor.conductor.continuity

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.handoff.HandoffDraft
import dev.shibasis.reaktor.conductor.handoff.HandoffPacket
import dev.shibasis.reaktor.conductor.handoff.NextStepContract
import dev.shibasis.reaktor.conductor.handoff.ReceiptVerdict
import dev.shibasis.reaktor.conductor.handoff.VerificationReceipt
import dev.shibasis.reaktor.conductor.lane.HarnessLane
import dev.shibasis.reaktor.conductor.lane.HarnessProvider
import dev.shibasis.reaktor.conductor.lane.LanePhase
import dev.shibasis.reaktor.conductor.lane.LaneRecovery
import dev.shibasis.reaktor.conductor.lane.RunHandle
import dev.shibasis.reaktor.conductor.lane.TranscriptCursor
import dev.shibasis.reaktor.conductor.lane.observe
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LaneContinuityTest {
    private val handle = RunHandle("b".repeat(64), "/work/project", "run-a", provider = RuntimeKind.ClaudeCode)
    private val cursor = TranscriptCursor("stream", 3)

    private fun idle(id: String = "lane-a", provider: HarnessProvider = HarnessProvider.Claude) =
        HarnessLane(id, provider, "repo/lane", "opus", surface = PlacementSurface.Desktop)

    private fun running(surface: PlacementSurface = PlacementSurface.Desktop): HarnessLane =
        HarnessLane("lane-a", HarnessProvider.Claude, "repo/lane", "opus", surface = surface)
            .attachHandle(handle)
            .acquireLease("lease-a", at = 0)
            .dispatch(at = 1)
            .observe(AgentEvent.Started(AgentId("claude"), ProviderSession(RuntimeKind.ClaudeCode, "s-a")), cursor, 2)

    private fun packet(target: String = "lane-b"): HandoffPacket = HandoffPacket.createSigned(
        HandoffDraft(
            packetId = "handoff:continuity:1",
            sourceLaneId = "lane-a",
            targetLaneId = target,
            workspaceCommit = "bec631d4c",
            touchedPathspecs = listOf("reaktor/plane-agentic/reaktor-conductor/src"),
            receipts = listOf(
                VerificationReceipt(":reaktor-conductor:jvmTest", 0, ReceiptVerdict.Passed, "a".repeat(64), 12),
            ),
            nextStep = NextStepContract(target, "Finish the lane", listOf("reaktor/plane-agentic/**")),
            createdAtEpochMillis = 1_765_390_000_000L,
        ),
    )

    @Test
    fun boundariesDeclareWhereTheSessionLivesAndWhetherARestartRejoinsIt() {
        val managed = DeliveryBoundary.of(HarnessProvider.Claude, PlacementSurface.Managed)
        assertEquals(SessionVisibility.HostChild, managed.visibility)
        assertFalse(managed.rejoinable)
        assertEquals(LaneRecovery.HOST_BOUND, managed.afterRestart)

        val shown = DeliveryBoundary.of(HarnessProvider.Codex, PlacementSurface.Desktop)
        assertEquals(SessionVisibility.ShownInVendorApp, shown.visibility)
        assertEquals(LaneRecovery.SHOWN_ONLY, shown.afterRestart)

        val resumed = DeliveryBoundary.of(HarnessProvider.Codex, PlacementSurface.Desktop, resuming = true)
        assertEquals(SessionVisibility.VendorApp, resumed.visibility)
        assertTrue(resumed.rejoinable)

        val custom = DeliveryBoundary.of(HarnessProvider.Custom, PlacementSurface.Desktop)
        assertEquals(SessionVisibility.HostChild, custom.visibility)
        assertEquals(LaneRecovery.CUSTOM_HARNESS, custom.afterRestart)

        assertTrue(DeliveryBoundary.of(running()).rejoinable)
    }

    @Test
    fun deliveryIsProvenOnlyByWhatTheVendorReportedBack() {
        assertEquals(DeliveryProof.NotSent, DeliveryProof.of(idle()))
        val leased = idle().attachHandle(handle).acquireLease("lease-a", at = 0)
        assertEquals(DeliveryProof.NotSent, DeliveryProof.of(leased))
        assertEquals(DeliveryProof.NotSent, DeliveryProof.of(leased.fail(at = 1, why = "quota")))
        val dispatched = leased.dispatch(at = 1)
        assertEquals(DeliveryProof.Unconfirmed, DeliveryProof.of(dispatched))
        assertEquals(DeliveryProof.Unconfirmed, DeliveryProof.of(dispatched.fail(at = 2, why = "refused")))

        val lane = running()
        assertEquals(DeliveryProof.Observed(cursor, "claude:s-a"), DeliveryProof.of(lane))
        val replayed = lane.progress(TranscriptCursor("stream", 2), at = 5)
        assertEquals(DeliveryProof.Observed(cursor, "claude:s-a"), DeliveryProof.of(replayed))
    }

    @Test
    fun aRestartRejoinsVendorSessionsAndMarksHostBoundTurnsLost() {
        assertEquals(ContinuityState.Live, LaneContinuity.of(running()).state)
        assertEquals(ContinuityState.Queued, LaneContinuity.of(idle()).state)

        val rejoining = LaneRecovery.recover(running(), at = 10).lane
        assertEquals(LanePhase.Reconnecting, rejoining.phase)
        assertEquals(ContinuityState.Rejoining("claude:s-a", cursor), LaneContinuity.of(rejoining).state)

        val lost = LaneContinuity.of(LaneRecovery.recover(running(PlacementSurface.Managed), at = 10).lane)
        assertEquals(ContinuityState.Lost(LaneRecovery.HOST_BOUND), lost.state)
        assertTrue(lost.needsHandoff)
        assertIs<DeliveryProof.Observed>(lost.proof)
    }

    @Test
    fun oneRunAndOneVendorSessionBelongToExactlyOneLane() {
        val owner = running()
        val granted = assertIs<OwnershipClaim.Granted>(LaneOwnership().claim(owner)).ownership
        assertEquals(setOf(handle.qualifiedId, "claude:s-a"), granted.held("lane-a"))

        val rival = idle("lane-b").attachHandle(handle)
        assertEquals(OwnershipClaim.Held(handle.qualifiedId, "lane-a"), granted.claim(rival))

        val freed = assertIs<OwnershipClaim.Granted>(granted.claim(owner.complete(at = 9))).ownership
        assertTrue(freed.held("lane-a").isEmpty())
        val taken = assertIs<OwnershipClaim.Granted>(freed.claim(rival)).ownership
        assertEquals("lane-b", taken.holder(handle.qualifiedId))

        val moved = granted.transfer("lane-a", "lane-b")
        assertEquals(setOf(handle.qualifiedId, "claude:s-a"), moved.held("lane-b"))
        assertTrue(moved.held("lane-a").isEmpty())
    }

    @Test
    fun migrationRefusesWhileTheSourceStillActsOrThePacketIsNotTheOneSigned() {
        val ownership = (LaneOwnership().claim(running()) as OwnershipClaim.Granted).ownership
        val live = assertIs<MigrationPlan.Refused>(
            ContextMigration.plan(running(), idle("lane-b"), packet(), ownership, at = 20),
        )
        assertTrue(live.reasons.single().contains("only one lane acts"))

        val paused = running().pause(at = 5)
        val tampered = packet().copy(workspaceCommit = "abcdef1")
        assertIs<MigrationPlan.Refused>(ContextMigration.plan(paused, idle("lane-b"), tampered, ownership, at = 20))
        assertIs<MigrationPlan.Refused>(ContextMigration.plan(paused, idle("lane-c"), packet(), ownership, at = 20))
        val busy = idle("lane-b").acquireLease("lease-b", at = 1)
        assertIs<MigrationPlan.Refused>(ContextMigration.plan(paused, busy, packet(), ownership, at = 20))

        val stolen = ownership.transfer("lane-a", "lane-z")
        val held = assertIs<MigrationPlan.Refused>(
            ContextMigration.plan(paused, idle("lane-b"), packet(), stolen, at = 20),
        )
        assertTrue(held.reasons.single().endsWith("belongs to lane-z"))
    }

    @Test
    fun aPausedVendorSessionMovesInPlaceToALaneOfTheSameProvider() {
        val paused = running().pause(at = 5)
        val ownership = (LaneOwnership().claim(paused) as OwnershipClaim.Granted).ownership
        val ready = assertIs<MigrationPlan.Ready>(
            ContextMigration.plan(paused, idle("lane-b"), packet(), ownership, at = 20),
        )
        assertEquals(LanePhase.Cancelled, ready.source.phase)
        assertEquals("claude:s-a", ready.brief.resumeSession)
        assertEquals(cursor, ready.brief.resumeAfter)
        assertEquals(PriorTurn.Stopped, ready.brief.priorTurn)
        assertEquals("lane-b", ready.ownership.holder("claude:s-a"))
        assertTrue(ready.brief.render().contains("Continue vendor session claude:s-a past 3"))

        val codex = assertIs<MigrationPlan.Ready>(
            ContextMigration.plan(paused, idle("lane-b", HarnessProvider.Codex), packet(), ownership, at = 20),
        )
        assertNull(codex.brief.resumeSession)
        assertTrue(codex.ownership.holders.isEmpty())
    }

    @Test
    fun aLostTurnIsNeverResentAndTheTargetIsToldItMayHaveActed() {
        val lost = LaneRecovery.recover(running(PlacementSurface.Managed), at = 10).lane
        val ownership = (LaneOwnership().claim(running(PlacementSurface.Managed)) as OwnershipClaim.Granted).ownership
        val ready = assertIs<MigrationPlan.Ready>(
            ContextMigration.plan(lost, idle("lane-b"), packet(), ownership, at = 20),
        )
        assertEquals(lost, ready.source)
        assertEquals(PriorTurn.MayHaveActed, ready.brief.priorTurn)
        assertNull(ready.brief.resumeSession)
        assertTrue(ready.ownership.holders.isEmpty())
        val text = ready.brief.render()
        assertTrue(text.contains("may already have acted"))
        assertTrue(text.contains("Verify the checkout at bec631d4c"))
        assertTrue(text.contains("Receipt: :reaktor-conductor:jvmTest Passed (12/0)"))
    }
}
