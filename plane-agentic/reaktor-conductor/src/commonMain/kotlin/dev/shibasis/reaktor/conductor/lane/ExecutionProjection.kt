package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.workspace.plan.PlanResources
import dev.shibasis.reaktor.state.MachinePosition
import kotlinx.serialization.Serializable

/**
 * The facts a board or DAG lays an execution out by. A change here moves a card; every other change to the lane
 * repaints its card where it already is.
 *
 * [subject] is the canonical `plan://` resource the lane works on and [parent] the lane that spawned it. The host binds
 * both, because no vendor names them.
 */
@Serializable
data class ExecutionPlace(
    val laneId: String,
    val provider: HarnessProvider,
    val surface: PlacementSurface,
    val subject: String? = null,
    val parent: String? = null,
) {
    init {
        require(subject == null || PlanResources.parse(subject) != null) {
            "Subject '$subject' is not a canonical plan:// resource"
        }
        require(parent != laneId) { "Lane '$laneId' cannot be its own parent" }
    }
}

/** One lane as the projection holds it. [revision] is the projection revision that last changed the row. */
@Serializable
data class ExecutionRow(
    val place: ExecutionPlace,
    val lane: HarnessLane,
    val revision: Long,
    val confirmedAt: Long,
)

/**
 * What one step changed. Only [added], [removed] and [moved] change layout; a [repainted] row keeps its place, so a
 * view redraws that card and nothing else. [unmatched] names lanes a fact spoke of that the projection does not hold:
 * the host reconciles to learn them instead of the projection inventing a row. [link] says the link to the host
 * dropped or came back in this step.
 */
@Serializable
data class ExecutionDelta(
    val revision: Long,
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    val moved: List<String> = emptyList(),
    val repainted: List<String> = emptyList(),
    val unmatched: List<String> = emptyList(),
    val link: Boolean = false,
) {
    val relayout: Boolean get() = added.isNotEmpty() || removed.isNotEmpty() || moved.isNotEmpty()

    val changed: Boolean get() = relayout || repainted.isNotEmpty() || link
}

data class ExecutionStep(val projection: ExecutionProjection, val delta: ExecutionDelta)

/**
 * The live execution view of a set of lanes, folded one fact at a time.
 *
 * A fact is a vendor event, a timer that fired, a move the host made itself, a binding, a dropped link or a snapshot;
 * each step names exactly the rows it changed. Rows keep the order they arrived in, so a lane that progresses, stalls
 * or finishes never shifts another card, and [layoutRevision] advances only when a row appears, leaves or changes
 * place: the one key a view lays out by.
 *
 * Reconciling never moves a lane back: a snapshot older than what the projection already folded keeps the newer copy,
 * and folding the same snapshot or event twice changes nothing.
 */
class ExecutionProjection private constructor(
    val revision: Long,
    val layoutRevision: Long,
    val order: List<String>,
    private val byLane: Map<String, ExecutionRow>,
    val droppedAt: Long?,
) {
    val rows: List<ExecutionRow> get() = order.map(byLane::getValue)

    val places: List<ExecutionPlace> get() = order.map { byLane.getValue(it).place }

    operator fun get(laneId: String): ExecutionRow? = byLane[laneId]

    fun freshness(laneId: String, now: Long): LaneFreshness? =
        byLane[laneId]?.let { it.lane.freshness(now, it.confirmedAt, droppedAt) }

    /** Takes a lane the host admitted, bound to [subject] and [parent]; a copy behind the held one keeps the held. */
    fun admit(lane: HarnessLane, at: Long, subject: String? = null, parent: String? = null): ExecutionStep {
        val held = byLane[lane.laneId]?.lane?.takeIf { it.isAheadOf(lane) } ?: lane
        val place = ExecutionPlace(held.laneId, held.provider, held.surface, subject, parent)
        return fold(listOf(ExecutionRow(place, held, revision, at)))
    }

    /** Folds one vendor event read at [cursor]. A replay the lane's cursor already covers changes nothing. */
    fun observe(laneId: String, event: AgentEvent, cursor: TranscriptCursor, at: Long): ExecutionStep {
        val row = byLane[laneId] ?: return unmatched(laneId)
        return fold(listOf(row.copy(lane = row.lane.observe(event, cursor, at), confirmedAt = at)))
    }

    /** Folds a timer the host fired. A timer armed for an earlier visit is stale and changes nothing. */
    fun timed(laneId: String, position: MachinePosition<LanePhase>, at: Long): ExecutionStep {
        val row = byLane[laneId] ?: return unmatched(laneId)
        val move = position.by ?: return unchanged()
        if (position.taken != row.lane.visit + 1 || !LaneLifecycle.allows(row.lane.phase, move, position.state)) {
            return unchanged()
        }
        return fold(listOf(row.copy(lane = row.lane.timed(position), confirmedAt = at)))
    }

    /** Folds a move the host made itself, such as a dispatch, pause or interruption; a stale write changes nothing. */
    fun record(lane: HarnessLane, at: Long): ExecutionStep {
        val row = byLane[lane.laneId] ?: return unmatched(lane.laneId)
        if (lane.visit < row.lane.visit) return unchanged()
        return fold(listOf(ExecutionRow(row.place.of(lane), lane, row.revision, at)))
    }

    /** Binds a lane to the plan item it works on and the lane that spawned it: the one change a vendor never makes. */
    fun bind(laneId: String, subject: String?, parent: String? = byLane[laneId]?.place?.parent): ExecutionStep {
        val row = byLane[laneId] ?: return unmatched(laneId)
        return fold(listOf(row.copy(place = row.place.copy(subject = subject, parent = parent))))
    }

    /** The link to the host dropped at [at]: every unfinished lane shows as unconfirmed until something confirms it. */
    fun dropped(at: Long): ExecutionStep = if (droppedAt != null) unchanged() else fold(rows, droppedAt = at)

    /**
     * Folds the host's authoritative list of lanes, read at [at]. Lanes it lists are confirmed, a lane it no longer
     * lists leaves, and a lane it lists that the projection never saw arrives at the end, after every card already laid
     * out. The newer of the held and listed copies of a lane wins, so a lagging snapshot never moves a lane back.
     */
    fun reconcile(snapshot: List<HarnessLane>, at: Long): ExecutionStep {
        val listed = snapshot.mapTo(LinkedHashSet()) { it.laneId }
        require(listed.size == snapshot.size) { "A snapshot lists each lane once" }
        val incoming = snapshot.map { lane ->
            val row = byLane[lane.laneId]
            val kept = row?.lane?.takeIf { it.isAheadOf(lane) } ?: lane
            ExecutionRow(row?.place?.of(kept) ?: ExecutionPlace(kept.laneId, kept.provider, kept.surface), kept,
                row?.revision ?: revision, at)
        }
        return fold(incoming, removals = order.filter { it !in listed }, droppedAt = null)
    }

    private fun fold(
        candidates: List<ExecutionRow>,
        removals: List<String> = emptyList(),
        droppedAt: Long? = this.droppedAt,
    ): ExecutionStep {
        val added = ArrayList<String>()
        val moved = ArrayList<String>()
        val repainted = ArrayList<String>()
        val changed = LinkedHashMap<String, ExecutionRow>()
        for (candidate in candidates) {
            val id = candidate.place.laneId
            val held = byLane[id]
            when {
                held == null -> added += id
                held.place != candidate.place -> moved += id
                held.lane != candidate.lane -> repainted += id
                held.unconfirmed(this.droppedAt) != candidate.unconfirmed(droppedAt) -> repainted += id
                else -> continue
            }
            changed[id] = candidate
        }
        val link = droppedAt != this.droppedAt
        if (changed.isEmpty() && removals.isEmpty() && !link) return unchanged()
        val next = revision + 1
        val lanes = LinkedHashMap(byLane)
        removals.forEach { lanes.remove(it) }
        changed.forEach { (id, row) -> lanes[id] = row.copy(revision = next) }
        val gone = removals.toSet()
        val ordered = (if (gone.isEmpty()) order else order.filter { it !in gone }) + added
        val relayout = added.isNotEmpty() || removals.isNotEmpty() || moved.isNotEmpty()
        return ExecutionStep(
            ExecutionProjection(next, if (relayout) layoutRevision + 1 else layoutRevision, ordered, lanes, droppedAt),
            ExecutionDelta(next, added, removals, moved, repainted, link = link),
        )
    }

    private fun unchanged() = ExecutionStep(this, ExecutionDelta(revision))

    private fun unmatched(laneId: String) = ExecutionStep(this, ExecutionDelta(revision, unmatched = listOf(laneId)))

    companion object {
        val Empty = ExecutionProjection(0L, 0L, emptyList(), emptyMap(), null)
    }
}

private fun ExecutionRow.unconfirmed(droppedAt: Long?): Boolean =
    droppedAt != null && confirmedAt <= droppedAt && !lane.isFinished

private fun ExecutionPlace.of(lane: HarnessLane): ExecutionPlace = when {
    lane.provider == provider && lane.surface == surface -> this
    else -> copy(provider = lane.provider, surface = lane.surface)
}

/** The copy further along: more visits, or as many with a transcript cursor further on, as a drain's progress is. */
private fun HarnessLane.isAheadOf(other: HarnessLane): Boolean =
    if (visit != other.visit) visit > other.visit else (cursor?.sequence ?: -1L) > (other.cursor?.sequence ?: -1L)
