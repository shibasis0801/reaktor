package dev.shibasis.reaktor.conductor.continuity

import dev.shibasis.reaktor.conductor.lane.HarnessLane
import dev.shibasis.reaktor.conductor.lane.NativeAddressState
import kotlinx.serialization.Serializable

sealed interface OwnershipClaim {
    data class Granted(val ownership: LaneOwnership) : OwnershipClaim

    /** [key] already belongs to [holder]; two lanes never drive one run or one vendor session. */
    data class Held(val key: String, val holder: String) : OwnershipClaim
}

/**
 * Which lane owns each run and each vendor session. A lane holds its run's qualified id and, once the vendor
 * published one, its native address; a finished lane holds nothing, so its session is free for a handoff to take.
 */
@Serializable
data class LaneOwnership(val holders: Map<String, String> = emptyMap()) {
    fun holder(key: String): String? = holders[key]

    fun held(laneId: String): Set<String> = holders.filterValues { it == laneId }.keys

    fun claim(lane: HarnessLane): OwnershipClaim {
        if (lane.isFinished) return OwnershipClaim.Granted(release(lane.laneId))
        val keys = keysOf(lane)
        keys.firstNotNullOfOrNull { key -> holders[key]?.takeIf { it != lane.laneId }?.let { key to it } }
            ?.let { (key, holder) -> return OwnershipClaim.Held(key, holder) }
        val kept = holders.filterValues { it != lane.laneId }
        return OwnershipClaim.Granted(LaneOwnership(kept + keys.associateWith { lane.laneId }))
    }

    fun release(laneId: String): LaneOwnership = LaneOwnership(holders.filterValues { it != laneId })

    /** Hands every key [from] holds to [to] in one step, so no instant exists where both or neither own the session. */
    fun transfer(from: String, to: String): LaneOwnership {
        require(from != to) { "A lane cannot transfer ownership to itself" }
        return LaneOwnership(holders.mapValues { (_, holder) -> if (holder == from) to else holder })
    }

    companion object {
        fun keysOf(lane: HarnessLane): Set<String> {
            val handle = lane.runHandle ?: return emptySet()
            val address = handle.nativeAddress?.takeIf { handle.nativeAddressState == NativeAddressState.Published }
            return setOfNotNull(handle.qualifiedId, address)
        }
    }
}
