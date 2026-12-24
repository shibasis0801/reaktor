package dev.shibasis.reaktor.work.spine

import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.execution.MAX_ATTEMPTS
import dev.shibasis.reaktor.work.execution.backoff

internal class StepTransitions(private val now: Long) {
    fun applyEvent(step: StepInput, event: WorkEventKind, fence: Long?): StepInput = when (step.state) {
        StepState.Running -> if (fence == step.fence) finishForward(step, event) else step
        StepState.Undoing -> if (fence == step.fence) finishUndo(step, event) else step
        StepState.Pending, StepState.Waiting -> finishIdle(step, event, fence)
        else -> step
    }

    fun expireLease(step: StepInput): StepInput {
        val lease = step.leaseUntilMs ?: return step
        if (lease > now) return step
        return when (step.state) {
            StepState.Running -> interruptForward(step)
            StepState.Undoing -> interruptUndo(step)
            else -> step
        }
    }

    fun expireWait(step: StepInput): StepInput {
        val due = step.dueAtMs ?: return step
        return if (step.state == StepState.Waiting && due <= now) finish(step, StepState.TimedOut) else step
    }

    fun finish(step: StepInput, state: StepState): StepInput = step.copy(
        state = state,
        flags = step.flags and WorkSpec.STEP_FLAG_RECONCILE.inv(),
        dueAtMs = null,
        leaseUntilMs = null,
        endedAtMs = now,
    )

    fun deadline(delay: Long): Long = if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay

    fun exhausted(fence: Long, attempt: Int): Boolean =
        now == Long.MAX_VALUE || fence == Long.MAX_VALUE || attempt == Int.MAX_VALUE

    private fun finishForward(step: StepInput, event: WorkEventKind): StepInput = when (event) {
        WorkEventKind.StepSucceeded -> finish(step, StepState.Succeeded)
        WorkEventKind.StepFailed -> finish(step, StepState.Failed)
        WorkEventKind.StepSkipped -> finish(step, StepState.Skipped)
        WorkEventKind.StepInterrupted -> interruptForward(step)
        else -> step
    }

    private fun finishUndo(step: StepInput, event: WorkEventKind): StepInput = when (event) {
        WorkEventKind.UndoSucceeded -> step.copy(state = StepState.Undone, dueAtMs = null, leaseUntilMs = null)
        WorkEventKind.UndoInterrupted -> interruptUndo(step)
        else -> step
    }

    private fun finishIdle(step: StepInput, event: WorkEventKind, fence: Long?): StepInput = when {
        event == WorkEventKind.SignalDelivered -> finish(step, StepState.Succeeded)

        event == WorkEventKind.StepSkipped && step.state == StepState.Pending && fence == null ->
            finish(step, StepState.Skipped)

        else -> step
    }

    private fun interruptForward(step: StepInput): StepInput {
        val base = release(step)
        val retriable = step.has(WorkSpec.STEP_FLAG_RETRIABLE)
        return when {
            step.attempt >= MAX_ATTEMPTS && retriable -> finish(base, StepState.Failed)

            step.attempt >= MAX_ATTEMPTS -> base.copy(state = StepState.Unknown)

            retriable -> retry(base, StepState.Pending, step.attempt)

            step.has(WorkSpec.STEP_FLAG_HAS_RECONCILE) ->
                retry(base.copy(flags = base.flags or WorkSpec.STEP_FLAG_RECONCILE), StepState.Pending, step.attempt)

            else -> base.copy(state = StepState.Unknown)
        }
    }

    private fun interruptUndo(step: StepInput): StepInput {
        val base = release(step)
        return if (step.undoAttempt >= MAX_ATTEMPTS) {
            base.copy(state = StepState.Unknown)
        } else {
            retry(base, StepState.Succeeded, step.undoAttempt)
        }
    }

    private fun release(step: StepInput): StepInput =
        step.copy(fence = if (step.fence == Long.MAX_VALUE) step.fence else step.fence + 1, leaseUntilMs = null)

    private fun retry(step: StepInput, state: StepState, attempt: Int): StepInput =
        step.copy(state = state, dueAtMs = deadline(backoff(attempt)))
}
