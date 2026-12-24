package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.state.MachineCheckpoint
import kotlin.time.Clock

/** Persist the visit, its time origin, immutable application data and owner fence in the same transaction. */
data class MachineRecord<D>(val checkpoint: MachineCheckpoint, val data: D, val fence: Long) {
    init {
        require(fence > 0)
    }
}

/** A store supplies a private slot and commits its replacement only when the transaction succeeds. */
class MachineSlot<D>(var record: MachineRecord<D>? = null)

class ActorFencedException internal constructor(name: String) :
    IllegalStateException("Actor ownership changed for $name")

/** The backing store must serialize across hosts and roll back on failure or cancellation. */
class MachineJournal<D>(
    private val store: ActorStateStore<String, MachineSlot<D>>,
    internal val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    init {
        require(store.exclusionMode == ActorExclusionMode.Exclusive) {
            "Durable hosting requires exclusive transactions"
        }
    }

    internal suspend fun commit(
        name: String,
        owner: Long?,
        starting: Boolean,
        turn: suspend (MachineRecord<D>?, Long) -> MachineRecord<D>,
    ): MachineRecord<D> = store.transact(name) { slot ->
        val prior = slot.record
        if (owner != null && prior?.fence != owner) throw ActorFencedException(name)
        val fence = if (starting) {
            val last = prior?.fence ?: 0L
            check(last < Long.MAX_VALUE) { "Actor fence exhausted" }
            last + 1
        } else {
            checkNotNull(owner)
        }
        turn(prior, fence).also { slot.record = it }
    }
}
