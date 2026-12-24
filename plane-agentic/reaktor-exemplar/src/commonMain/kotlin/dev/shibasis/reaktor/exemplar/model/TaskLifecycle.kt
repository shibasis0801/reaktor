package dev.shibasis.reaktor.exemplar.model

import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration.Companion.hours

/**
 * Canonical control-state machine for [TaskPhase].
 *
 * Demonstrates all three modes of `reaktor-state`:
 * - **Checks:** `TaskSyncActor` and `TaskServer` validate moves.
 * - **Owns:** `TaskLedger` installs `law` in a V3 Store gate.
 * - **Simulates:** tests prove reachability via `assertValid()`, shortest paths, TLA+, and V3 round-trip.
 */
object TaskLifecycle : StateMachine<TaskPhase>(
    states = TaskPhase.entries,
    entry = setOf(TaskPhase.Backlog),
    finals = setOf(TaskPhase.Archived),
    inFlight = setOf(TaskPhase.InReview),
    name = "TaskLifecycle",
) {
    val start by move(TaskPhase.Backlog, into = TaskPhase.Active)
    val block by move(TaskPhase.Active, into = TaskPhase.Blocked)
    val unblock by move(TaskPhase.Blocked, into = TaskPhase.Active)
    val submit by move(TaskPhase.Active, into = TaskPhase.InReview)
    val review by move(TaskPhase.InReview, into = setOf(TaskPhase.Active, TaskPhase.Done))
    val escalate by move(TaskPhase.InReview, into = TaskPhase.Blocked, after = 24.hours)
    val reopen by move(TaskPhase.Done, into = TaskPhase.Active)
    val archive by move(
        setOf(TaskPhase.Backlog, TaskPhase.Blocked, TaskPhase.Done),
        into = TaskPhase.Archived,
    )
}
