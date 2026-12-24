package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.MachinePosition
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.state.deadline
import dev.shibasis.reaktor.state.timedMoveDue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration.Companion.milliseconds

/** A [MachineActor]'s control state and extended data, published together after every change. */
data class MachineSnapshot<S : Enum<S>, D>(
    val position: MachinePosition<S>,
    val data: D,
    val fence: Long? = null,
) {
    val state: S get() = position.state
}

/**
 * An actor whose control flow is a [StateMachine] and whose extended state is [D].
 *
 * Moves happen only inside the actor's loop — from [receive] through [fire], or from a timed move
 * the actor arms for itself — so a move, the data it carries and the reaction in [onMoved] form one
 * turn that nothing interleaves with. Timed moves are real: arriving in a state arms the move due
 * soonest as loop work, a later move re-arms or disarms it, and it commits only against the visit it
 * was armed for.
 *
 * Override [journal] to restore across incarnations and hosts. Durable handlers read their own writes through
 * [turnSnapshot]. The public snapshot and ask results become visible only after the exclusive transaction commits.
 * Keep external effects idempotent and fence them separately from the store transaction.
 */
abstract class MachineActor<M : Any, S : Enum<S>, D>(
    graph: Graph,
    key: ActorKey<M>,
    val machine: StateMachine<S>,
    private val initialData: D,
    mailboxPolicy: MailboxPolicy = MailboxPolicy(),
    restartPolicy: ActorRestartPolicy = ActorRestartPolicy(),
) : ActorNode<M>(graph, key, mailboxPolicy, restartPolicy = restartPolicy) {
    private var instance = MachineInstance(machine)
    private val current = MutableStateFlow(MachineSnapshot(instance.position.value, initialData))
    private var staged: MachineSnapshot<S, D>? = null
    private var timerDeadline: Long? = null

    protected open val journal: MachineJournal<D>? get() = null
    protected val turnSnapshot: MachineSnapshot<S, D> get() = staged ?: current.value
    internal final override val transactional: Boolean get() = journal != null

    /** A restart or takeover invalidates callbacks carrying the old fence. */
    val fence: Long? get() = current.value.fence

    suspend fun sendFenced(expected: Long, message: M) {
        require(transactional && expected > 0)
        enqueueGuarded(message) { fence == expected }
    }

    val snapshot: StateFlow<MachineSnapshot<S, D>> = current.asStateFlow()

    val state: S get() = current.value.state

    val data: D get() = current.value.data

    override val shapeAttributes: Map<String, String>
        get() = super.shapeAttributes + mapOf("machine" to machine.machineName, "machineState" to state.name)

    /** Moves along [move] with [data], inside a turn. Throws V3 `Refusal` when the move is not open. */
    protected suspend fun fire(move: Move.To<S>, data: D = turnSnapshot.data): S {
        val from = instance.state
        val to = instance.fire(move)
        moved(from, move, to, data)
        return to
    }

    /** Moves along branching [move] into [into] with [data], inside a turn. Throws V3 `Refusal` when not allowed. */
    protected suspend fun fire(move: Move.Choice<S>, into: S, data: D = turnSnapshot.data): S {
        val from = instance.state
        val to = instance.fire(move, into)
        moved(from, move, to, data)
        return to
    }

    /** Replaces the data without moving. */
    protected fun update(data: D) {
        val next = MachineSnapshot(instance.position.value, data, turnSnapshot.fence)
        if (transactional) {
            check(staged != null) { "Durable updates require an actor turn" }
            staged = next
        } else {
            current.value = next
        }
    }

    /** Restores a case recorded elsewhere — call it from [preStart]; the timed move due there is armed. */
    protected fun resume(state: S, data: D) {
        check(!transactional) { "A durable actor resumes from its journal" }
        instance = MachineInstance.resume(machine, state)
        current.value = MachineSnapshot(instance.position.value, data)
        arm()
    }

    /** Picks the branch of a timed choice move; a machine with one must override this. */
    protected open fun chooseTimed(move: Move.Choice<S>, from: S): S =
        error("${machine.machineName}.${move.name} is a timed choice; ${key.qualifiedName} must override chooseTimed")

    /** Runs inside the same turn as the move, before a durable store commits it. */
    protected open suspend fun onMoved(from: S, move: Move<S>, to: S) {}

    internal override suspend fun onIncarnationReset() {
        if (transactional) return
        instance = MachineInstance(machine)
        current.value = MachineSnapshot(instance.position.value, initialData)
    }

    internal final override suspend fun startIncarnation() {
        val durable = journal
        if (durable == null) {
            preStart()
            arm()
        } else {
            commit(durable, starting = true) { preStart() }
        }
    }

    internal final override suspend fun performTurn(work: LoopWork) {
        val durable = journal
        if (durable == null) work.run() else commit(durable, false, work)
    }

    private suspend fun commit(durable: MachineJournal<D>, starting: Boolean, work: LoopWork) {
        val previous = instance.checkpoint()
        val visit = instance.position.value
        try {
            durable.commit(key.storeName, fence, starting) { prior, nextFence ->
                staged = if (starting) restore(prior, nextFence) else current.value
                work.run()
                MachineRecord(instance.checkpoint(), turnSnapshot.data, nextFence)
            }
            current.value = checkNotNull(staged)
        } catch (error: Throwable) {
            instance = MachineInstance.resume(machine, previous, ::recordedTime)
            if (!starting && error !is ActorFencedException) arm()
            throw error
        } finally {
            staged = null
        }
        if (starting || visit !== instance.position.value) arm()
    }

    private fun recordedTime(): Long = timerDeadline ?: checkNotNull(journal).nowMillis()

    private fun restore(prior: MachineRecord<D>?, nextFence: Long): MachineSnapshot<S, D> {
        if (prior == null) {
            instance = MachineInstance(machine, clock = ::recordedTime)
            return MachineSnapshot(instance.position.value, initialData, nextFence)
        }
        instance = MachineInstance.resume(machine, prior.checkpoint, ::recordedTime)
        return MachineSnapshot(instance.position.value, prior.data, nextFence)
    }

    private suspend fun moved(from: S, move: Move<S>, to: S, data: D) {
        update(data)
        if (!transactional) arm()
        onMoved(from, move, to)
    }

    private fun arm() {
        val scheduledInstance = instance
        val position = scheduledInstance.position.value
        val due = machine.timedMoveDue(position.state)
        if (due == null || position.enteredAtMillis == Long.MAX_VALUE) {
            cancelTimer(DUE_TIMER)
            return
        }
        val delay = journal?.let {
            val origin = position.enteredAtMillis
            (due.deadline(origin) - maxOf(origin, it.nowMillis())).coerceAtLeast(0).milliseconds
        } ?: due.afterMillis.milliseconds
        scheduleLoopWork(DUE_TIMER, delay) { fireDue(scheduledInstance, position, due) }
    }

    /**
     * Commits [move] only on the very visit it was armed for. A due move can already sit in the mailbox when a
     * restart or [resume] replaces the instance and the new one reaches an equal position, so the instance and
     * position are compared by identity, before [chooseTimed] runs any code for a visit that is over.
     */
    private suspend fun fireDue(scheduledInstance: MachineInstance<S>, position: MachinePosition<S>, move: Move<S>) {
        if (instance !== scheduledInstance || instance.position.value !== position) return
        val target = when (move) {
            is Move.To -> machine.next(position.state, move) ?: return
            is Move.Choice -> chooseTimed(move, position.state)
        }
        check(machine.allows(position.state, move, target)) {
            "${machine.machineName}.${move.name} cannot go from ${position.state.name} to ${target.name}"
        }
        // Match TimedMoves. Chained visits overdue after downtime keep their original deadlines.
        if (transactional) timerDeadline = move.deadline(position.enteredAtMillis)
        val fired = try {
            instance.fireFrom(position, move, target)
        } finally {
            timerDeadline = null
        }
        if (fired) moved(position.state, move, target, turnSnapshot.data)
    }

    private companion object {
        const val DUE_TIMER = "reaktor.machine.due"
    }
}
