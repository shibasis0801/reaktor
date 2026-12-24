package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.isUnknown
import dev.shibasis.reaktor.state.MachinePosition
import dev.shibasis.reaktor.work.graph.Refusal

/**
 * Folds one provider event, read at [cursor], into the lane.
 *
 * The vendor binding a session is the pickup; every later event is progress. A lane never throws on what its vendor
 * reports: an event it cannot take, an event after a terminal phase, or one the cursor already covers leaves it as it
 * is, so a stream replayed after reconnecting is idempotent.
 */
fun HarnessLane.observe(event: AgentEvent, cursor: TranscriptCursor, at: Long): HarnessLane = when {
    isFinished -> this
    event is AgentEvent.Started -> orSelf { addressed(event.session).started(cursor, at) }
    event is AgentEvent.Finished -> orSelf { finished(event.outcome, cursor, at) }
    phase in Progressing -> progress(cursor, at)
    else -> this
}

/** Folds a move a restored timer fired, such as a stall or a lapsed pickup, back into the persisted lane. */
fun HarnessLane.timed(position: MachinePosition<LanePhase>): HarnessLane {
    val move = requireNotNull(position.by) { "A timed position names the move that fired" }
    require(position.taken == visit + 1 && LaneLifecycle.allows(phase, move, position.state)) {
        "Lane '$laneId' at visit $visit cannot take ${move.name} into ${position.state}"
    }
    return copy(
        phase = position.state,
        visit = position.taken,
        lastMove = move.name,
        enteredAtMillis = position.enteredAtMillis,
        reason = "${move.name} after ${position.enteredAtMillis - enteredAtMillis} ms in $phase",
    )
}

private val Progressing = setOf(LanePhase.Running, LanePhase.Stalled, LanePhase.Draining)

private fun HarnessLane.started(cursor: TranscriptCursor, at: Long): HarnessLane = when (phase) {
    LanePhase.Dispatched -> pickUp(cursor, at)
    LanePhase.Leased -> startRun(cursor, at)
    LanePhase.Reconnecting -> reattach(at).progress(cursor, at)
    else -> this
}

private fun HarnessLane.finished(outcome: AgentOutcome, cursor: TranscriptCursor, at: Long): HarnessLane = when {
    outcome.isUnknown -> lose(at, outcome.failure ?: "The session ended without an outcome")
    outcome.interrupted -> cancel(at, outcome.failure ?: "Interrupted")
    !outcome.ok -> fail(at, outcome.failure)
    phase == LanePhase.Dispatched -> pickUp(cursor, at).complete(at)
    phase == LanePhase.Leased -> startRun(cursor, at).complete(at)
    else -> complete(at)
}

/** The vendor's own session id becomes the handle's native address; a session it cannot address is said so. */
private fun HarnessLane.addressed(session: ProviderSession?): HarnessLane {
    val handle = runHandle ?: return this
    val address = session?.takeIf { it.runtime == provider.toRuntimeKind() }?.let(::nativeAddress)
    return if (address == null) copy(runHandle = handle.markUnavailable()) else publishNativeAddress(address)
}

private fun nativeAddress(session: ProviderSession): String? {
    val prefix = when (session.runtime) {
        RuntimeKind.ClaudeCode -> "claude"
        RuntimeKind.Codex -> "codex"
        RuntimeKind.Gemini -> "agy"
        else -> return null
    }
    return "$prefix:${session.sessionId}".takeIf { RunHandle.isNativeAddress(it) }
}

private inline fun HarnessLane.orSelf(move: HarnessLane.() -> HarnessLane): HarnessLane = try {
    move()
} catch (_: Refusal) {
    this
}
