package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.PlanChange
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.holder
import dev.shibasis.reaktor.conductor.workspace.taskgraph.Presence
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.ClaimState")
enum class ClaimState { Unassigned, Claimed, Live, Stale, Completed, LastChangedBy, Unavailable;

    val active: Boolean get() = this == Claimed || this == Live || this == Stale || this == Unavailable
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanClaim")
data class PlanClaim(
    val state: ClaimState,
    val holder: BoardActor? = null,
    val since: Long? = null,
    val lastActionAt: Long? = null,
    val profileRevision: Long? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanClaims")
data class PlanClaims(val claims: Map<String, PlanClaim> = emptyMap(), val nextChangeAt: Long? = null) {
    fun of(item: PlanItem): PlanClaim = claims[item.id] ?: when (item.status) {
        PlanStatus.Done, PlanStatus.Dropped -> PlanClaim(ClaimState.LastChangedBy, item.by, item.changedAt, profileRevision = item.by?.profileRevision)
        else -> PlanClaim(ClaimState.Unassigned)
    }

    fun active(): PlanClaims = copy(claims = claims.filterValues { it.state.active })

    companion object {
        const val FreshMillis = Presence.FreshMillis

        fun resolve(plan: WorkPlan, presence: Presence?, now: Long, freshMillis: Long = FreshMillis): PlanClaims {
            val seen = presence?.heartbeats.orEmpty().associateBy { it.agentId }
            val closers = closers(plan)
            val boundaries = mutableListOf<Long>()
            fun working(item: PlanItem): PlanClaim {
                val lease = item.lease
                val holder = lease?.by ?: item.by
                if (presence == null) return PlanClaim(ClaimState.Unavailable, holder, lease?.takenAt ?: item.changedAt)
                val agent = holder?.let(PlanIdentity::agent)?.let(seen::get)
                val until = lease?.expiresAt
                if (until != null && until <= now) return PlanClaim(ClaimState.Stale, holder, until)
                until?.let(boundaries::add)
                if (agent?.live != true) return PlanClaim(ClaimState.Claimed, holder, lease?.takenAt ?: item.changedAt)
                if (!agent.connected) boundaries += agent.lastSeen + freshMillis
                return PlanClaim(ClaimState.Live, holder, lease?.takenAt ?: item.changedAt, agent.lastActionAt.takeIf { it > 0 })
            }
            val claims = plan.items.mapNotNull { item ->
                when (item.status) {
                    PlanStatus.Doing -> item.id to working(item)
                    PlanStatus.Done -> closers[item.id]?.let { item.id to PlanClaim(ClaimState.Completed, it.by, it.at, profileRevision = it.by.profileRevision) }
                    else -> null
                }
            }.toMap()
            return PlanClaims(claims, boundaries.filter { it > now }.minOrNull())
        }

        private fun closers(plan: WorkPlan): Map<String, PlanChange> {
            val marker = " → ${PlanStatus.Done.label}"
            val closed = HashMap<String, PlanChange>()
            plan.changes.sortedBy { it.revision }.forEach { change ->
                change.summary.filter { it.endsWith(marker) }.forEach { closed[it.removeSuffix(marker)] = change }
            }
            return closed
        }
    }
}
