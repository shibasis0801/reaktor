package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.db.ObjectDatabase
import kotlinx.serialization.serializer

/**
 * Durable lanes. Every write swaps the exact lane it moved from, so two hosts cannot both move one lane and a stale
 * writer re-reads instead of overwriting. [recover] is the restart path: it never re-sends a turn that left the host.
 */
class LaneJournal(
    private val database: ObjectDatabase,
    namespace: String = DEFAULT_NAMESPACE,
) {
    private val bucket = "$namespace/lanes"

    suspend fun find(laneId: String): HarnessLane? =
        database.get(bucket, laneId, HarnessLane::class, serializer<HarnessLane>())?.value

    suspend fun all(): List<HarnessLane> =
        database.getAll(bucket, HarnessLane::class, serializer<HarnessLane>()).map { it.value }

    /** Records [next] over [current], or as a new lane when [current] is null; false when another writer won. */
    suspend fun record(current: HarnessLane?, next: HarnessLane): Boolean {
        require(current == null || current.laneId == next.laneId) { "A lane keeps its id" }
        require(current == null || next.visit >= current.visit) { "Lane '${next.laneId}' cannot move back a visit" }
        return database.compareAndSet(bucket, next.laneId, current, next, serializer<HarnessLane>())
    }

    /** Plans every unfinished lane after a restart and records the lane each plan leaves behind. */
    suspend fun recover(at: Long): List<RecoveredLane> = all().filterNot { it.isFinished }.mapNotNull { lane ->
        LaneRecovery.recover(lane, at).takeIf { it.lane == lane || record(lane, it.lane) }
    }

    companion object {
        const val DEFAULT_NAMESPACE = "reaktor/lanes"
    }
}
