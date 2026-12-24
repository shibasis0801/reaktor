package dev.shibasis.reaktor.db.sync.recovery

import dev.shibasis.reaktor.db.sync.Sync
import dev.shibasis.reaktor.db.sync.SyncFailure
import dev.shibasis.reaktor.db.sync.SyncMachine
import dev.shibasis.reaktor.state.MachineCheckpoint
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.deadline
import kotlinx.serialization.Serializable

/** The active visit and its next backoff travel with the same durable cursor as the sync data. */
@Serializable
internal data class Schedule(
    val position: MachineCheckpoint,
    val backoffMs: Long,
    val reason: SyncFailure.Kind? = null,
) {
    init {
        require(backoffMs in Sync.FIRST_RETRY_MS..Sync.MAX_RETRY_MS)
    }

    fun deadline(): Long = SyncMachine.retry.deadline(position.enteredAtMillis)

    fun retry(at: Long, reason: SyncFailure.Kind): Schedule {
        val instance = MachineInstance.resume(SyncMachine, position) { minOf(at, deadline()) }
        instance.fire(SyncMachine.retry)
        return Schedule(instance.checkpoint(), backoffMs, reason)
    }

    companion object {
        fun start(clock: () -> Long, backoff: Long): Schedule {
            val instance = MachineInstance(SyncMachine, clock = clock)
            instance.fire(SyncMachine.startSync)
            return Schedule(instance.checkpoint(), backoff)
        }
    }
}
