package dev.shibasis.reaktor.conductor.workspace.taskgraph

import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.conductor.workspace.ResolvedTaskSeat
import dev.shibasis.reaktor.conductor.workspace.TaskSeat

typealias SeatResolver = (TaskSeat) -> ResolvedTaskSeat

interface Heartbeat {
    val agentId: String?
    val live: Boolean
    val connected: Boolean
    val lastSeen: Long
    val lastActionAt: Long
}

interface Presence {
    val heartbeats: List<Heartbeat>

    companion object {
        const val FreshMillis = 300_000L
    }
}

interface PlanProfile {
    val planKinds: Set<PlanKind>
    val planRefs: List<String>
}

object ActorLabel {
    fun labelled(text: String): Boolean = text.length > 2 && text.first() == '(' && text.last() == ')'

    fun name(text: String): String = if (labelled(text)) text.substring(1, text.length - 1).substringAfterLast(", ") else text
}
