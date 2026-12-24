package dev.shibasis.reaktor.conductor.workspace.team

import dev.shibasis.reaktor.conductor.Entitlement
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.taskgraph.Heartbeat
import dev.shibasis.reaktor.conductor.workspace.taskgraph.Presence
import kotlinx.serialization.Serializable

@Serializable
enum class PresenceState { Working, Waiting, Gone }

@Serializable
data class AgentHeldItem(val thread: String, val item: String, val title: String)

@Serializable
data class AgentPresence(
    val actor: BoardActor,
    val runtime: RuntimeKind,
    val configuredModel: String? = null,
    val configuredEffort: String? = null,
    val quotaPools: List<Entitlement> = emptyList(),
    val quota: String = "Remaining quota is unknown",
    override val live: Boolean,
    override val connected: Boolean,
    override val lastSeen: Long,
    val lastAction: String = "",
    override val lastActionAt: Long = 0,
    val held: List<AgentHeldItem> = emptyList(),
    val state: PresenceState = PresenceState.Working,
    val stateAt: Long = 0,
    val beforeRestart: Boolean = false,
) : Heartbeat {
    override val agentId: String? get() = actor.agent
}

@Serializable
data class AgentPresencePage(val agents: List<AgentPresence>, val observedAt: Long) : Presence {
    override val heartbeats: List<Heartbeat> get() = agents

    fun at(now: Long, freshMillis: Long = FreshMillis, doorMillis: Long = DoorMillis): AgentPresencePage = copy(observedAt = now, agents = agents.map { agent ->
        val connected = agent.connected && now - observedAt < doorMillis
        agent.copy(connected = connected, live = agent.state != PresenceState.Gone && (connected || now >= agent.lastSeen && now - agent.lastSeen < freshMillis))
    })

    companion object {
        const val FreshMillis = Presence.FreshMillis
        const val DoorMillis = 90_000L
    }
}
