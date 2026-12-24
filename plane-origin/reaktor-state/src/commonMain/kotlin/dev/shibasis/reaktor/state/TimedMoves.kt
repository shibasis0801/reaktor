package dev.shibasis.reaktor.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** Picks the target of a timed [Move.Choice] fired from a state; only the host knows which branch is true. */
fun interface TimedChoice<S : Enum<S>> {
    fun choose(move: Move.Choice<S>, from: S): S
}

/**
 * Makes `after = ...` real for one [MachineInstance].
 *
 * Whenever the instance arrives somewhere — a self-loop included — the timed moves open there are
 * armed, and the one due soonest fires when its delay elapses; ties go to the move declared first.
 * Anything else that moves the instance first cancels the timer, and the firing itself commits
 * through [MachineInstance.fireFrom] against the position it was armed for, so a stale timer can
 * never move a later visit.
 *
 * Use the same clock domain for the instance and scheduler. Overdue moves commit at their
 * original deadlines so chained timers after restart agree with uninterrupted virtual time.
 */
class TimedMoves<S : Enum<S>>(
    private val instance: MachineInstance<S>,
    scope: CoroutineScope,
    private val choice: TimedChoice<S>? = null,
    private val fired: (MachinePosition<S>) -> Unit = {},
) : AutoCloseable {
    init {
        require(choice != null || instance.machine.allMoves().none { it.isTimed && it is Move.Choice<*> }) {
            "${instance.machine.machineName} has timed choice moves, so its timers need a TimedChoice"
        }
    }

    private val timers: Job = scope.launch {
        instance.position.collectLatest { position -> armFor(position) }
    }

    /** The timed move that will fire from [state] if nothing else moves the instance first. */
    fun due(state: S): Move<S>? = instance.machine.timedMoveDue(state)

    private suspend fun armFor(position: MachinePosition<S>) {
        val move = due(position.state) ?: return
        val deadline = move.deadline(position.enteredAtMillis)
        if (deadline <= position.enteredAtMillis) return
        val remaining = instance.remaining(position.enteredAtMillis, deadline)
        if (remaining > 0) delay(remaining) else yield()
        if (instance.position.value != position) return
        val target = targetOf(move, position.state)
        instance.advance(position, move, target, deadline)?.let(fired)
    }

    private fun targetOf(move: Move<S>, from: S): S {
        val target = when (move) {
            is Move.To -> requireNotNull(instance.machine.next(from, move))
            is Move.Choice -> requireNotNull(choice).choose(move, from)
        }
        check(instance.machine.allows(from, move, target)) {
            "${instance.machine.machineName}.${move.name} cannot fire from ${from.name} into ${target.name}"
        }
        return target
    }

    override fun close() {
        timers.cancel()
    }
}

/** The timed move open from [from] with the shortest delay, ties going to the move declared first. */
fun <S : Enum<S>> StateMachine<S>.timedMoveDue(from: S): Move<S>? = moves(from)
    .filter { it.isTimed }
    .minWithOrNull(compareBy<Move<S>> { it.afterMillis }.thenBy { it.index })
