package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.state.MachineCheckpoint
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.work.graph.Refusal
import kotlinx.serialization.Serializable

@Serializable
enum class HarnessProvider {
    Claude,
    Codex,
    Antigravity,
    Custom,
    ;

    fun toRuntimeKind(): RuntimeKind = when (this) {
        Claude -> RuntimeKind.ClaudeCode
        Codex -> RuntimeKind.Codex
        Antigravity -> RuntimeKind.Gemini
        Custom -> RuntimeKind.Local
    }
}

@Serializable
data class TranscriptCursor(
    val streamId: String,
    val sequence: Long = 0L,
    val lastEventId: String? = null,
) {
    init {
        require(streamId.isNotBlank() && streamId.length <= MAX_ID_LENGTH) {
            "Transcript streamId must be non-blank (<= $MAX_ID_LENGTH chars)"
        }
        require(sequence >= 0L) { "Transcript cursor sequence must be non-negative" }
        require(lastEventId == null || (lastEventId.isNotBlank() && lastEventId.length <= MAX_ID_LENGTH)) {
            "lastEventId must be null or non-blank (<= $MAX_ID_LENGTH chars)"
        }
    }

    /** An event at or below this cursor was already folded in; a replay after reconnecting must not count it twice. */
    fun covers(next: TranscriptCursor): Boolean {
        require(next.streamId == streamId) { "Transcript cursor streamId cannot change mid-run" }
        return next.sequence <= sequence
    }

    companion object {
        private const val MAX_ID_LENGTH: Int = 128
    }
}

sealed interface LaneTransitionOutcome {
    data class Advanced(val lane: HarnessLane) : LaneTransitionOutcome

    data class Refused(
        val laneId: String,
        val from: LanePhase,
        val reason: String,
    ) : LaneTransitionOutcome
}

/**
 * Provider-neutral execution lane binding identity, workspace root, model tier, capacity lease and transcript cursor
 * under [LaneLifecycle].
 *
 * A persisted lane restores its timers: [checkpoint] carries the visit and the instant its phase began, so a host that
 * restarts arms the same deadlines. [surface] says where the vendor session lives and [resuming] whether the turn
 * continues a session the vendor already held; together they decide [LaneRecovery].
 */
@Serializable
data class HarnessLane(
    val laneId: String,
    val provider: HarnessProvider,
    val workspaceRoot: String,
    val modelTier: String,
    val phase: LanePhase = LanePhase.Idle,
    val capacityLeaseId: String? = null,
    val cursor: TranscriptCursor? = null,
    val customProviderName: String? = null,
    val runHandle: RunHandle? = null,
    val surface: PlacementSurface = PlacementSurface.Managed,
    val resuming: Boolean = false,
    val visit: Long = 0L,
    val lastMove: String? = null,
    val enteredAtMillis: Long = 0L,
    val progressAtMillis: Long? = null,
    val reason: String? = null,
) {
    init {
        require(laneId.matches(LaneIdRegex)) { "Invalid laneId '$laneId'" }
        require(isSafeWorkspaceRoot(workspaceRoot)) { "Workspace root must be non-blank and free of '..' segments" }
        require(modelTier.isNotBlank() && modelTier.length <= MAX_TIER_LENGTH) {
            "modelTier must be non-blank (<= $MAX_TIER_LENGTH chars)"
        }
        require(provider != HarnessProvider.Custom || !customProviderName.isNullOrBlank()) {
            "Custom harness provider requires a non-blank customProviderName"
        }
        require(phase !in LEASE_REQUIRED_PHASES || !capacityLeaseId.isNullOrBlank()) {
            "Phase $phase requires an active capacityLeaseId"
        }
        require(visit >= 0L && enteredAtMillis >= 0L) { "Lane visit and phase origin must be non-negative" }
    }

    val checkpoint: MachineCheckpoint
        get() = MachineCheckpoint(LaneLifecycle.machineName, phase.name, visit, lastMove, enteredAtMillis)

    val isFinished: Boolean get() = phase in LaneLifecycle.finals

    fun acquireLease(leaseId: String, at: Long): HarnessLane {
        require(leaseId.isNotBlank() && leaseId.length <= MAX_LEASE_LENGTH) { "leaseId must be non-blank" }
        return copy(capacityLeaseId = leaseId).moved(LaneLifecycle.acquireLease, at)
    }

    fun dispatch(at: Long): HarnessLane = moved(LaneLifecycle.dispatch, at)

    fun pickUp(initialCursor: TranscriptCursor, at: Long): HarnessLane =
        copy(cursor = initialCursor, progressAtMillis = at).moved(LaneLifecycle.pickUp, at)

    fun startRun(initialCursor: TranscriptCursor, at: Long): HarnessLane =
        copy(cursor = initialCursor, progressAtMillis = at).moved(LaneLifecycle.startRun, at)

    fun attachHandle(handle: RunHandle): HarnessLane {
        require(handle.provider == provider.toRuntimeKind()) {
            "Run handle provider ${handle.provider} does not match lane provider $provider"
        }
        val current = runHandle
        require(current == null || current.ref == handle.ref) {
            "Lane '$laneId' is already bound to handle ${current?.qualifiedId}"
        }
        return copy(runHandle = handle)
    }

    fun publishNativeAddress(address: String, revision: Long? = null): HarnessLane {
        val current = requireNotNull(runHandle) { "Lane '$laneId' has no attached run handle" }
        return copy(runHandle = current.withNativeAddress(address, revision ?: current.revision))
    }

    /** Progress re-arms the stall timer and recovers a stalled lane; an event the cursor already covers is a no-op. */
    fun progress(next: TranscriptCursor, at: Long): HarnessLane {
        require(phase in PROGRESS_PHASES) { "Cannot record progress in phase $phase" }
        if (cursor?.covers(next) == true) return this
        val advanced = copy(cursor = next, progressAtMillis = at)
        return if (phase == LanePhase.Draining) advanced else advanced.moved(LaneLifecycle.progress, at)
    }

    fun pause(at: Long): HarnessLane = moved(LaneLifecycle.pause, at)

    fun resume(at: Long): HarnessLane = moved(LaneLifecycle.resume, at)

    fun beginDrain(at: Long): HarnessLane = moved(LaneLifecycle.beginDrain, at)

    fun complete(at: Long): HarnessLane = moved(LaneLifecycle.complete, at)

    fun fail(at: Long, why: String? = null): HarnessLane = moved(LaneLifecycle.fail, at, why)

    fun cancel(at: Long, why: String? = null): HarnessLane = moved(LaneLifecycle.cancel, at, why)

    fun detach(at: Long, why: String): HarnessLane = moved(LaneLifecycle.detach, at, why)

    fun reattach(at: Long): HarnessLane = moved(LaneLifecycle.reattach, at, why = null)

    fun lose(at: Long, why: String): HarnessLane = moved(LaneLifecycle.lose, at, why)

    fun tryMove(move: Move.To<LanePhase>, at: Long, why: String? = reason): LaneTransitionOutcome = try {
        LaneTransitionOutcome.Advanced(moved(move, at, why))
    } catch (refusal: Refusal) {
        LaneTransitionOutcome.Refused(laneId, phase, refusal.message ?: "Illegal transition")
    }

    private fun moved(move: Move.To<LanePhase>, at: Long, why: String? = reason): HarnessLane = copy(
        phase = LaneLifecycle.step(phase, move),
        visit = visit + 1,
        lastMove = move.name,
        enteredAtMillis = maxOf(at, enteredAtMillis),
        reason = why,
    )

    companion object {
        private val LaneIdRegex = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        private const val MAX_TIER_LENGTH: Int = 64
        private const val MAX_LEASE_LENGTH: Int = 128
        private val LEASE_REQUIRED_PHASES: Set<LanePhase> = setOf(
            LanePhase.Leased,
            LanePhase.Dispatched,
            LanePhase.Running,
            LanePhase.Stalled,
            LanePhase.Paused,
            LanePhase.Draining,
            LanePhase.Reconnecting,
        )
        private val PROGRESS_PHASES: Set<LanePhase> = setOf(LanePhase.Running, LanePhase.Stalled, LanePhase.Draining)

        private fun isSafeWorkspaceRoot(root: String): Boolean {
            if (root.isBlank() || '\u0000' in root) return false
            return root.replace('\\', '/').split('/').none { segment -> segment == ".." }
        }
    }
}
