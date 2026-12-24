package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.operation.replay.MutationJournal
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred

/**
 * Request-id replay for mutations. A caller's request id is reserved atomically before admission, so two
 * concurrent identical calls dispatch once and the second awaits the first. The argument digest is
 * compared separately: a reused id never stands for different arguments.
 */
internal class CallReplays(private val limit: Int, directory: Path? = null) {
    private val journal = directory?.let(::MutationJournal)

    data class Key(val caller: CallCaller, val requestId: String)

    sealed interface Reservation {
        class Owned(val key: Key) : Reservation

        class Replayed(val outcome: CompletableDeferred<Outcome>) : Reservation

        data object Conflict : Reservation
    }

    private class Slot(val digest: String, val outcome: CompletableDeferred<Outcome> = CompletableDeferred()) {
        var dispatched = false
    }

    private val slots = object : LinkedHashMap<Key, Slot>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Slot>) =
            size > limit && eldest.value.outcome.isCompleted
    }

    fun reserve(key: Key, digest: String): Reservation {
        val candidate = Slot(digest)
        val existing = synchronized(slots) {
            slots.putIfAbsent(key, candidate)
        }
        if (existing != null) {
            return if (existing.digest != digest) Reservation.Conflict else Reservation.Replayed(existing.outcome)
        }
        return recover(key, candidate)
    }

    private fun recover(key: Key, slot: Slot): Reservation {
        val previous = try {
            journal?.lookup(key, slot.digest)
        } catch (_: Exception) {
            MutationJournal.uncertain("The replay record is unreadable.")
        } catch (error: Throwable) {
            synchronized(slots) {
                if (slots[key] === slot) slots.remove(key)
            }
            slot.outcome.completeExceptionally(error)
            throw error
        } ?: return Reservation.Owned(key)
        synchronized(slots) {
            if (slots[key] === slot) slots.remove(key)
        }
        slot.outcome.complete(previous)
        return Reservation.Replayed(slot.outcome)
    }

    /** The claim is the cross-generation cutoff. No effect may start before it succeeds. */
    fun begin(key: Key): Outcome? {
        val slot = synchronized(slots) { slots.getValue(key) }
        val previous = try {
            journal?.claim(key, slot.digest)
        } catch (_: Exception) {
            MutationJournal.uncertain("Could not confirm the exclusive request claim.")
        }
        slot.dispatched = previous == null
        return previous
    }

    fun complete(key: Key, outcome: Outcome): Outcome {
        val slot = synchronized(slots) { slots.getValue(key) }
        val terminal = try {
            if (slot.dispatched) journal?.publish(key, slot.digest, outcome)
            outcome
        } catch (_: Exception) {
            MutationJournal.uncertain("The call ran but saving the answer failed.")
        }
        slot.outcome.complete(terminal)
        return terminal
    }

    fun interrupt(key: Key, failure: Outcome) {
        val dispatched = synchronized(slots) { slots[key]?.dispatched == true }
        if (dispatched) complete(key, failure) else release(key, failure)
    }

    /** Frees an id whose call was never dispatched; waiters receive [outcome] and a later retry is admitted again. */
    fun release(key: Key, outcome: Outcome) {
        synchronized(slots) { slots.remove(key) }?.outcome?.complete(outcome)
    }

    private companion object {
        const val INITIAL_CAPACITY = 64
        const val LOAD_FACTOR = 0.75f
    }
}
