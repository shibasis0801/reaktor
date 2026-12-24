package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Witness
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlin.math.ceil
import kotlin.time.Clock

/** A visit is identified by [taken], including self-loops. Time is in the host's persistent clock domain. */
data class MachinePosition<S : Enum<S>>(
    val state: S,
    val taken: Long,
    val by: Move<S>?,
    val enteredAtMillis: Long = 0L,
)

/** Stable names survive declaration reordering. Persist with the data changed by the move. */
@Serializable
data class MachineCheckpoint(
    val machine: String,
    val stateName: String,
    val taken: Long,
    val verb: String?,
    val enteredAtMillis: Long,
)

/** Absolute deadline in the same clock domain as the persisted visit, saturated at the last instant. */
fun Move<*>.deadline(origin: Long): Long {
    require(isTimed && origin >= 0)
    val delay = ceil(afterMillis).toLong().coerceAtLeast(1)
    return origin + minOf(delay, Long.MAX_VALUE - origin)
}

private fun wallMillis(): Long = Clock.System.now().toEpochMilliseconds()

/** Each successful CAS publishes a single consistent state, move, visit number and time origin. */
class MachineInstance<S : Enum<S>> private constructor(
    val machine: StateMachine<S>,
    start: MachinePosition<S>,
    private val clock: () -> Long,
) {
    constructor(
        machine: StateMachine<S>,
        initial: S = machine.firstEntry(),
        clock: () -> Long = ::wallMillis,
    ) : this(machine, MachinePosition(initial, 0L, null, clock()), clock) {
        require(initial in machine.entry) { "${machine.machineName} cannot start in ${initial.name}" }
    }

    init {
        require(start.state in machine.states && start.taken >= 0 && start.enteredAtMillis >= 0)
    }

    private val current = MutableStateFlow(start)
    val position: StateFlow<MachinePosition<S>> = current.asStateFlow()
    val state: S get() = current.value.state
    val isFinished: Boolean get() = machine.transitions.isFinal(state.ordinal)

    fun checkpoint(): MachineCheckpoint {
        val at = current.value
        return MachineCheckpoint(machine.machineName, at.state.name, at.taken, at.by?.name, at.enteredAtMillis)
    }

    fun isOpen(move: Move<S>): Boolean = machine.isOpen(state, move)

    fun tryFire(move: Move.To<S>): S? = commit(move) { from -> machine.next(from, move) }

    fun tryFire(move: Move.Choice<S>, into: S): S? = commit(move) { from -> machine.next(from, move, into) }

    fun fire(move: Move.To<S>): S = tryFire(move) ?: throw refusal(move, null)

    fun fire(move: Move.Choice<S>, into: S): S = tryFire(move, into) ?: throw refusal(move, into)

    /** A stale timer or retry cannot move a later visit, even when its state has the same name. */
    fun fireFrom(expected: MachinePosition<S>, move: Move<S>, into: S): Boolean =
        advance(expected, move, into, clock()) != null

    internal fun remaining(origin: Long, deadline: Long): Long = (deadline - maxOf(origin, clock())).coerceAtLeast(0)

    internal fun advance(
        expected: MachinePosition<S>,
        move: Move<S>,
        into: S,
        at: Long,
    ): MachinePosition<S>? {
        if (!machine.allows(expected.state, move, into)) return null
        check(expected.taken < Long.MAX_VALUE) { "Visit number exhausted" }
        val next = MachinePosition(into, expected.taken + 1, move, maxOf(at, expected.enteredAtMillis))
        return next.takeIf { current.compareAndSet(expected, next) }
    }

    private inline fun commit(move: Move<S>, target: (S) -> S?): S? {
        while (true) {
            val here = current.value
            val next = target(here.state) ?: return null
            if (fireFrom(here, move, next)) return next
        }
    }

    private fun refusal(move: Move<S>, into: S?): Refusal {
        val branch = into?.let { " to ${it.name}" }.orEmpty()
        val reason = "${machine.machineName} cannot take ${move.name} from ${state.name}$branch"
        return Refusal(Witness(clause = Clause.VALIDITY, reason = reason))
    }

    override fun toString(): String = "MachineInstance(${machine.machineName} at ${state.name})"

    companion object {
        /** Imports a trusted state without move history. Supply its origin to preserve an armed deadline. */
        fun <S : Enum<S>> resume(
            machine: StateMachine<S>,
            state: S,
            taken: Long = 0L,
            enteredAtMillis: Long? = null,
            clock: () -> Long = ::wallMillis,
        ): MachineInstance<S> = MachineInstance(
            machine,
            MachinePosition(state, taken, null, enteredAtMillis ?: clock()),
            clock,
        )

        fun <S : Enum<S>> resume(
            machine: StateMachine<S>,
            checkpoint: MachineCheckpoint,
            clock: () -> Long = ::wallMillis,
        ): MachineInstance<S> = MachineInstance(machine, machine.restore(checkpoint), clock)

        /** The first record is an entry. Later records must be a contiguous legal path in recorded time. */
        fun <S : Enum<S>> replay(
            machine: StateMachine<S>,
            history: Iterable<MachineCheckpoint>,
            clock: () -> Long = ::wallMillis,
        ): MachineInstance<S> {
            val records = history.iterator()
            require(records.hasNext())
            var prior = machine.restore(records.next())
            require(prior.taken == 0L && prior.state in machine.entry)
            for (record in records) {
                val next = machine.restore(record)
                require(next.taken == prior.taken + 1 && next.enteredAtMillis >= prior.enteredAtMillis)
                require(machine.allows(prior.state, requireNotNull(next.by), next.state))
                prior = next
            }
            return MachineInstance(machine, prior, clock)
        }
    }
}

private fun <S : Enum<S>> StateMachine<S>.restore(record: MachineCheckpoint): MachinePosition<S> {
    require(record.machine == machineName && record.taken >= 0 && record.enteredAtMillis >= 0)
    val state = requireNotNull(states.find { it.name == record.stateName })
    val move = record.verb?.let { requireNotNull(move(it)) { "Unknown move $it" } }
    if (move != null) require(record.taken > 0 && states.any { allows(it, move, state) })
    return MachinePosition(state, record.taken, move, record.enteredAtMillis)
}

/** The lowest ordinal makes multi-entry startup deterministic. */
fun <S : Enum<S>> StateMachine<S>.firstEntry(): S = entry.minBy { it.ordinal }
