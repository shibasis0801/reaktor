package dev.shibasis.reaktor.work.spine

import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.execution.backoff
import dev.shibasis.reaktor.work.execution.pureEffectKey
import dev.shibasis.reaktor.work.run.RunState

enum class WorkKernelBackend { Auto, NativeCpp, PureKotlin }

object WorkSpec {
    const val ABI_VERSION: Int = 1
    const val FINGERPRINT: Long = 0x3ce6db043db96c68L
    const val OK: Int = 0
    const val CMD_NONE: Int = 0
    const val CMD_CLAIM_STEP: Int = 1 shl 0
    const val CMD_START_UNDO: Int = 1 shl 1
    const val CMD_SCHEDULE_WAKE: Int = 1 shl 2
    const val CMD_NOTIFY_PARENT: Int = 1 shl 3
    const val CMD_QUARANTINE_RUN: Int = 1 shl 4
    const val STEP_FLAG_RETRIABLE: Int = 1 shl 0
    const val STEP_FLAG_HAS_RECONCILE: Int = 1 shl 1
    const val STEP_FLAG_HAS_UNDO: Int = 1 shl 2
    const val STEP_FLAG_RECONCILE: Int = 1 shl 3
    const val STEP_FLAG_HANDLED: Int = 1 shl 4
    const val STEP_FLAG_IS_OUTPUT: Int = 1 shl 5
    const val STEP_FLAG_READY: Int = 1 shl 6
    const val RUN_FLAG_CANCEL_REQUESTED: Int = 1 shl 0
    const val RUN_FLAG_HAS_PARENT: Int = 1 shl 1
    const val RUN_FLAG_PARENT_NOTIFIED: Int = 1 shl 2
    const val RUN_FLAG_COMPENSATING: Int = 1 shl 3
}

enum class WorkEventKind(val wireCode: Int) {
    Tick(0),
    StepSucceeded(1),
    StepFailed(2),
    StepInterrupted(3),
    StepSkipped(4),
    UndoSucceeded(5),
    UndoInterrupted(6),
    CancelRequested(7),
    SignalDelivered(8),
    LeaseExpired(9),
    ParentNotified(10),
}

enum class AdoptionKind(val wireCode: Int) {
    Same(0),
    Pinned(1),
    Compatible(2),
    Migrate(3),
    Quarantine(4);

    companion object {
        fun fromWireCode(code: Int): AdoptionKind = entries.firstOrNull { it.wireCode == code } ?: Quarantine
    }
}

enum class CursorLeasePhase(val wireCode: Int) {
    Leased(0),
    Expired(1);

    companion object {
        fun fromWireCode(code: Int): CursorLeasePhase = if (code == 0) Leased else Expired
    }
}

enum class EffectKind(val wireCode: Int) {
    Forward(0),
    Undo(1),
}

data class StepInput(
    val state: StepState,
    val attempt: Int = 0,
    val undoAttempt: Int = 0,
    val flags: Int = 0,
    val fence: Long = 0L,
    val leaseUntilMs: Long? = null,
    val dueAtMs: Long? = null,
    val endedAtMs: Long? = null,
    val leaseDurationMs: Long = 30_000L,
) {
    init {
        require(attempt >= 0 && undoAttempt >= 0) { "Attempt numbers must be non-negative" }
        require(leaseDurationMs > 0L) { "Step lease duration must be positive" }
    }

    internal fun has(flag: Int): Boolean = (flags and flag) != 0
}

data class ReduceInput(
    val runState: RunState,
    val event: WorkEventKind,
    val eventStepIndex: Int = -1,
    val flags: Int = 0,
    val capacity: Int = 4,
    val nowMs: Long,
    val steps: List<StepInput>,
    val eventFence: Long? = null,
)

data class ReduceOutput(
    val nextRunState: RunState,
    val commandsMask: Int,
    val claimedStepIndex: Int,
    val undoingStepIndex: Int,
    val nextWakeMs: Long?,
    val targetStepNextState: StepState,
    val targetStepNextAttempt: Int,
    val nextRunFlags: Int,
    val nextSteps: List<StepInput>,
    val claimedStepIndices: List<Int>,
)

data class AdoptionInput(
    val workflowInstalled: Boolean,
    val exactMatchesTarget: Boolean,
    val exactMatchesPinned: Boolean,
    val hasInflightStep: Boolean,
    val migrationMatchesAndFits: Boolean,
    val compatibleMatchesAndFits: Boolean,
)

data class EffectKeyInput(
    val scopeKey: String,
    val runId: String,
    val stepPath: String,
    val effectPathOverride: String? = null,
    val effectEpoch: Long = 0L,
    val action: EffectKind = EffectKind.Forward,
)

interface WorkSpine {
    val backend: WorkKernelBackend

    fun backoffMs(attempt: Int): Long

    fun reduce(input: ReduceInput): ReduceOutput

    fun reverseUndo(steps: List<StepInput>): Int

    fun resolveAdoption(input: AdoptionInput): AdoptionKind

    fun cursorPhase(seenAtMs: Long, leaseMs: Long, nowMs: Long): CursorLeasePhase

    fun computeEffectKey(input: EffectKeyInput): String

    companion object {
        private val native by lazy(::nativeWorkSpine)

        fun select(backend: WorkKernelBackend = WorkKernelBackend.Auto): WorkSpine = when (backend) {
            WorkKernelBackend.Auto -> native ?: PureWorkSpine

            WorkKernelBackend.NativeCpp ->
                checkNotNull(native) { "A compatible libreaktor_work native library is unavailable" }

            WorkKernelBackend.PureKotlin -> PureWorkSpine
        }
    }
}

object PureWorkSpine : WorkSpine {
    override val backend: WorkKernelBackend = WorkKernelBackend.PureKotlin

    override fun backoffMs(attempt: Int): Long = backoff(attempt)

    override fun reduce(input: ReduceInput): ReduceOutput = WorkflowReduction(input).run()

    override fun reverseUndo(steps: List<StepInput>): Int = steps.indices
        .filter { steps[it].has(WorkSpec.STEP_FLAG_HAS_UNDO) && steps[it].state == StepState.Succeeded }
        .maxWithOrNull(compareBy({ steps[it].endedAtMs ?: 0L }, { it })) ?: -1

    override fun resolveAdoption(input: AdoptionInput): AdoptionKind = when {
        !input.workflowInstalled -> AdoptionKind.Quarantine
        input.exactMatchesTarget -> AdoptionKind.Same
        input.exactMatchesPinned -> AdoptionKind.Pinned
        input.hasInflightStep -> AdoptionKind.Quarantine
        input.migrationMatchesAndFits -> AdoptionKind.Migrate
        input.compatibleMatchesAndFits -> AdoptionKind.Compatible
        else -> AdoptionKind.Quarantine
    }

    override fun cursorPhase(seenAtMs: Long, leaseMs: Long, nowMs: Long): CursorLeasePhase {
        require(leaseMs > 0L) { "Cursor leaseMillis must be positive" }
        return if (seenAtMs <= Long.MAX_VALUE - leaseMs && nowMs >= seenAtMs + leaseMs) {
            CursorLeasePhase.Expired
        } else {
            CursorLeasePhase.Leased
        }
    }

    override fun computeEffectKey(input: EffectKeyInput): String = pureEffectKey(input)
}

private class WorkflowReduction(private val input: ReduceInput) {
    private val steps = input.steps.toMutableList()
    private val transitions = StepTransitions(input.nowMs)
    private var flags = input.flags
    private var commands = WorkSpec.CMD_NONE
    private val claims = ArrayList<Int>()
    private var undoing = -1
    private var nextWake: Long? = null
    private val now: Long get() = input.nowMs
    private val cancelled: Boolean get() = flag(WorkSpec.RUN_FLAG_CANCEL_REQUESTED)

    fun run(): ReduceOutput {
        val next = when {
            input.runState == RunState.Quarantined -> {
                commands = WorkSpec.CMD_QUARANTINE_RUN
                RunState.Quarantined
            }

            input.runState.finished -> input.runState

            else -> advance()
        }
        if (next.finished) notifyParent()
        return outcome(next)
    }

    private fun advance(): RunState {
        for (index in steps.indices) steps[index] = transitions.expireLease(steps[index])
        applyEvent()
        if (mustCompensate()) return compensate()
        for (index in steps.indices) steps[index] = transitions.expireWait(steps[index])
        return if (mustCompensate()) compensate() else forward()
    }

    private fun mustCompensate(): Boolean =
        cancelled || flag(WorkSpec.RUN_FLAG_COMPENSATING) || input.runState == RunState.Compensating ||
            steps.any { it.state in failing && !it.has(WorkSpec.STEP_FLAG_HANDLED) }

    private fun notifyParent() {
        if (!flag(WorkSpec.RUN_FLAG_HAS_PARENT)) return
        if (input.runState.finished && input.event == WorkEventKind.ParentNotified) {
            flags = flags or WorkSpec.RUN_FLAG_PARENT_NOTIFIED
        }
        if (!flag(WorkSpec.RUN_FLAG_PARENT_NOTIFIED)) {
            commands = commands or WorkSpec.CMD_NOTIFY_PARENT
            wakeAt(now)
        }
    }

    private fun outcome(state: RunState): ReduceOutput {
        val claimed = claims.firstOrNull() ?: -1
        val summaryIndex = when {
            input.eventStepIndex in steps.indices -> input.eventStepIndex
            claimed >= 0 -> claimed
            else -> undoing
        }
        val target = steps.getOrNull(summaryIndex)
        val startsUndo = summaryIndex == undoing && undoing >= 0
        val finishesUndo = input.event in undoEvents && summaryIndex == input.eventStepIndex
        val attempt = if (startsUndo || finishesUndo) target?.undoAttempt else target?.attempt
        return ReduceOutput(
            state, commands, claimed, undoing, nextWake, target?.state ?: StepState.Pending,
            attempt ?: 0, flags, steps.toList(), claims.toList(),
        )
    }

    private fun applyEvent() {
        if (input.event == WorkEventKind.CancelRequested) {
            flags = flags or WorkSpec.RUN_FLAG_CANCEL_REQUESTED
            return
        }
        val index = input.eventStepIndex
        val step = steps.getOrNull(index) ?: return
        steps[index] = transitions.applyEvent(step, input.event, input.eventFence)
    }

    private fun forward(): RunState {
        var capacity = input.capacity
        var deferred = false
        for ((index, step) in steps.withIndex()) {
            when (step.state) {
                StepState.Running, StepState.Undoing -> step.leaseUntilMs?.let(::wakeAt)

                StepState.Waiting -> step.dueAtMs?.let(::wakeAt)

                StepState.Pending -> when (claim(index, step, capacity)) {
                    Claim.Started -> capacity--
                    Claim.Deferred -> deferred = true
                    Claim.None -> Unit
                }

                else -> Unit
            }
        }
        return forwardState(deferred)
    }

    private fun claim(index: Int, step: StepInput, capacity: Int): Claim {
        if (!step.has(WorkSpec.STEP_FLAG_READY)) return Claim.None
        val due = step.dueAtMs
        return when {
            due != null && due > now -> {
                wakeAt(due)
                Claim.None
            }

            transitions.exhausted(step.fence, step.attempt) -> {
                steps[index] = step.copy(state = StepState.Unknown, dueAtMs = null)
                Claim.None
            }

            capacity <= 0 -> {
                wakeAt(now)
                Claim.Deferred
            }

            else -> startForward(index, step)
        }
    }

    private fun startForward(index: Int, step: StepInput): Claim {
        val lease = transitions.deadline(step.leaseDurationMs)
        steps[index] = step.copy(
            state = StepState.Running, attempt = step.attempt + 1, fence = step.fence + 1,
            dueAtMs = null, leaseUntilMs = lease,
        )
        claims += index
        commands = commands or WorkSpec.CMD_CLAIM_STEP
        wakeAt(lease)
        return Claim.Started
    }

    private fun forwardState(deferred: Boolean): RunState {
        if (steps.all { it.state.settled }) {
            val output = steps.firstOrNull { it.has(WorkSpec.STEP_FLAG_IS_OUTPUT) }
            return if (output == null || output.state == StepState.Succeeded) RunState.Succeeded else RunState.Failed
        }
        return when {
            deferred || steps.any { it.state == StepState.Running } -> RunState.Running
            steps.any { it.state == StepState.Unknown } -> RunState.Blocked
            else -> RunState.Waiting
        }
    }

    private fun compensate(): RunState {
        flags = flags or WorkSpec.RUN_FLAG_COMPENSATING
        cancelIdle()
        if (steps.any { it.state == StepState.Running || it.state == StepState.Undoing }) return RunState.Compensating
        if (steps.any { it.state == StepState.Unknown && it.undoAttempt > 0 }) return RunState.Blocked
        val index = PureWorkSpine.reverseUndo(steps)
        if (index < 0) return if (cancelled) RunState.Cancelled else RunState.Failed
        return scheduleUndo(index, steps[index])
    }

    private fun cancelIdle() {
        for ((index, step) in steps.withIndex()) {
            when (step.state) {
                StepState.Pending, StepState.Waiting -> steps[index] = transitions.finish(step, StepState.Cancelled)
                StepState.Running, StepState.Undoing -> step.leaseUntilMs?.let(::wakeAt)
                else -> Unit
            }
        }
    }

    private fun scheduleUndo(index: Int, step: StepInput): RunState {
        val due = step.dueAtMs
        when {
            due != null && due > now -> wakeAt(due)
            transitions.exhausted(step.fence, step.undoAttempt) -> return RunState.Blocked
            input.capacity <= 0 -> wakeAt(now)
            else -> startUndo(index, step)
        }
        return RunState.Compensating
    }

    private fun startUndo(index: Int, step: StepInput) {
        val lease = transitions.deadline(step.leaseDurationMs)
        steps[index] = step.copy(
            state = StepState.Undoing, undoAttempt = step.undoAttempt + 1, fence = step.fence + 1,
            dueAtMs = null, leaseUntilMs = lease,
        )
        undoing = index
        commands = commands or WorkSpec.CMD_START_UNDO
        wakeAt(lease)
    }

    private fun wakeAt(at: Long) {
        nextWake = minOf(nextWake ?: at, at)
        commands = commands or WorkSpec.CMD_SCHEDULE_WAKE
    }

    private fun flag(bit: Int): Boolean = (flags and bit) != 0

    private enum class Claim { None, Deferred, Started }

    private companion object {
        val failing = setOf(StepState.Failed, StepState.TimedOut)
        val undoEvents = setOf(WorkEventKind.UndoSucceeded, WorkEventKind.UndoInterrupted)
    }
}

internal expect fun nativeWorkSpine(): WorkSpine?
