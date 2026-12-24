package dev.shibasis.reaktor.work.spine

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.run.WorkScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WorkDualBackendTest {
    private val pure: WorkSpine = WorkSpine.select(WorkKernelBackend.PureKotlin)

    private fun activeBackends(): List<WorkSpine> {
        val auto = WorkSpine.select()
        val configured = System.getProperty("reaktor.work.library") ?: System.getenv("REAKTOR_WORK_LIBRARY")
        if (!configured.isNullOrBlank()) assertEquals(WorkKernelBackend.NativeCpp, auto.backend)
        return listOf(pure, auto).distinctBy { it.backend }
    }

    @Test
    fun replayCarriesEveryClaimAndIgnoresStaleCompletion() {
        val pending = StepInput(StepState.Pending, flags = WorkSpec.STEP_FLAG_READY, leaseDurationMs = 10L)
        val start = ReduceInput(RunState.Running, WorkEventKind.Tick, nowMs = 0L, steps = List(2) { pending })
        for (spine in activeBackends()) {
            val claimed = spine.reduce(start)
            assertEquals(listOf(0, 1), claimed.claimedStepIndices)
            assertEquals(listOf(1L, 1L), claimed.nextSteps.map { it.fence })
            val completion = start.copy(
                runState = claimed.nextRunState,
                steps = claimed.nextSteps,
                flags = claimed.nextRunFlags,
                event = WorkEventKind.StepSucceeded,
                eventStepIndex = 1,
                eventFence = 0L,
                nowMs = 1L,
            )
            assertEquals(claimed.nextSteps, spine.reduce(completion).nextSteps)
            val done = spine.reduce(completion.copy(eventFence = 1L))
            assertEquals(listOf(StepState.Running, StepState.Succeeded), done.nextSteps.map { it.state })
        }
    }

    @Test
    fun cancellingReplaysUndoInReverseOrder() {
        val completed = StepInput(StepState.Succeeded, flags = WorkSpec.STEP_FLAG_HAS_UNDO, endedAtMs = 5L)
        val input = ReduceInput(
            RunState.Running, WorkEventKind.CancelRequested, nowMs = 6L,
            steps = listOf(completed.copy(endedAtMs = 1L), completed, completed),
        )
        for (spine in activeBackends()) {
            var output = spine.reduce(input)
            for (index in listOf(2, 1, 0)) {
                assertEquals(index, output.undoingStepIndex)
                output = spine.reduce(
                    input.copy(
                        runState = output.nextRunState,
                        flags = output.nextRunFlags,
                        steps = output.nextSteps,
                        event = WorkEventKind.UndoSucceeded,
                        eventStepIndex = index,
                        eventFence = output.nextSteps[index].fence,
                    ),
                )
            }
            assertEquals(RunState.Cancelled, output.nextRunState)
            assertTrue(output.nextSteps.all { it.state == StepState.Undone })
        }
    }

    @Test
    fun pureReducerForwardInterruptAndReverseUndoMatchAcrossBackends() {
        val steps = listOf(
            StepInput(
                state = StepState.Succeeded,
                attempt = 1,
                flags = WorkSpec.STEP_FLAG_HAS_UNDO or WorkSpec.STEP_FLAG_RETRIABLE,
                fence = 1L,
                endedAtMs = 100L,
            ),
            StepInput(
                state = StepState.Running,
                attempt = 3,
                flags = WorkSpec.STEP_FLAG_RETRIABLE or WorkSpec.STEP_FLAG_IS_OUTPUT,
                fence = 3L,
                leaseUntilMs = 200L,
            ),
        )
        val input = ReduceInput(RunState.Running, WorkEventKind.Tick, capacity = 2, nowMs = 250L, steps = steps)
        val expected = pure.reduce(input)
        assertEquals(RunState.Compensating, expected.nextRunState)
        assertEquals(0, expected.undoingStepIndex)
        assertTrue((expected.commandsMask and WorkSpec.CMD_START_UNDO) != 0)
        for (spine in activeBackends()) {
            assertEquals(expected, spine.reduce(input))
            assertEquals(1_000L, spine.backoffMs(1))
            assertEquals(60_000L, spine.backoffMs(10))
        }
    }

    @Test
    fun adoptionCursorLeaseAndEffectKeyEpochSeparationMatchAcrossBackends() {
        val scope = WorkScope("prod", "app-a", "tenant-1", PrincipalRef("u-1", PrincipalKind.USER))
        val fwd0 = EffectKeyInput(scope.key, "run-1", "charge", null, 0L, EffectKind.Forward)
        val fwd1 = EffectKeyInput(scope.key, "run-1", "charge", null, 1L, EffectKind.Forward)
        val undo0 = EffectKeyInput(scope.key, "run-1", "charge", null, 0L, EffectKind.Undo)
        val migrated = EffectKeyInput(scope.key, "run-1", "charge_v2", "charge", 0L, EffectKind.Forward)
        val expectedFwd0 = pure.computeEffectKey(fwd0)
        val expectedFwd1 = pure.computeEffectKey(fwd1)
        val expectedUndo0 = pure.computeEffectKey(undo0)
        assertNotEquals(expectedFwd0, expectedFwd1)
        assertNotEquals(expectedFwd0, expectedUndo0)
        assertNotEquals(expectedFwd1, expectedUndo0)
        for (spine in activeBackends()) {
            assertEquals(expectedFwd0, spine.computeEffectKey(fwd0))
            assertEquals(expectedFwd1, spine.computeEffectKey(fwd1))
            assertEquals(expectedUndo0, spine.computeEffectKey(undo0))
            assertEquals(expectedFwd0, spine.computeEffectKey(migrated))
            assertEquals(CursorLeasePhase.Leased, spine.cursorPhase(1_000L, 500L, 1_499L))
            assertEquals(CursorLeasePhase.Expired, spine.cursorPhase(1_000L, 500L, 1_500L))
            assertEquals(CursorLeasePhase.Leased, spine.cursorPhase(Long.MAX_VALUE - 10L, 500L, Long.MAX_VALUE))
            assertEquals(
                AdoptionKind.Migrate,
                spine.resolveAdoption(AdoptionInput(true, false, false, false, true, true)),
            )
            assertEquals(
                AdoptionKind.Quarantine,
                spine.resolveAdoption(AdoptionInput(true, false, false, true, true, true)),
            )
        }
    }
}
