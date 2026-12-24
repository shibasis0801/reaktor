package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookNeed
import dev.shibasis.reaktor.work.graph.PlaybookStep

private const val Coordinator = "protocol coordinator"

internal data class TurnGroup(
    val round: Int,
    val kind: EventKind,
    val agents: List<AgentId>,
    val task: String,
    val visibility: Visibility,
    val needs: List<TurnGroup> = emptyList(),
    val peers: List<TurnGroup> = emptyList(),
    val rootPeers: Boolean = false,
    val delegate: Boolean = false,
) {
    fun key(agent: AgentId) = "$round:${kind.name}:${agent.value}"
    val keys: List<String> get() = agents.map(::key)
}

internal data class ProtocolPlaybook(val name: String, val groups: List<TurnGroup>) {
    fun template(): Playbook = Playbook(
        name,
        groups.flatMap(TurnGroup::agents).associate { "agent:${it.value}" to ActorRole.AGENT } + (Coordinator to ActorRole.SERVICE),
        groups.flatMap { group ->
            val antecedents = group.needs.flatMap(TurnGroup::keys).map { PlaybookNeed.At(it) }
            group.agents.map { agent ->
                val key = group.key(agent)
                PlaybookStep(key, PlaybookAction.Agent(group.kind.name), "agent:${agent.value}", Coordinator,
                    antecedents.takeIf { it.isNotEmpty() }?.let { PlaybookNeed.All(it) },
                    delegate = group.delegate)
            }
        },
    )
}

internal fun Protocol.turns(prompt: String, participants: List<AgentSpec>): ProtocolPlaybook {
    val everybody = participants.map(AgentSpec::id)
    val everything = setOf(EventKind.Proposal, EventKind.Critique, EventKind.Revision, EventKind.Synthesis)
    return when (this) {
        is Protocol.Ask -> ProtocolPlaybook("ask", listOf(TurnGroup(1, EventKind.Proposal, listOf(agent), prompt, Visibility.Shared)))
        is Protocol.All -> ProtocolPlaybook("all", listOf(
            TurnGroup(1, EventKind.Proposal, agents.ifEmpty { everybody }, prompt, if (blind) Visibility.Blind else Visibility.Shared),
        ))
        is Protocol.Council -> {
            val roster = agents.ifEmpty { everybody }
            val proposals = TurnGroup(1, EventKind.Proposal, roster, prompt, Visibility.Blind, delegate = true)
            val critiques = TurnGroup(2, EventKind.Critique, roster, CRITIQUE_INSTRUCTION, Visibility.Shared,
                needs = listOf(proposals), peers = listOf(proposals), delegate = true)
            val review = if (critique && roster.size > 1) listOf(critiques) else emptyList()
            val synthesis = if (roster.size > 1) listOf(TurnGroup(3, EventKind.Synthesis, listOf(synthesizer ?: roster.first()),
                "$prompt\n\n$SYNTHESIS_INSTRUCTION", Visibility.Shared.copy(peerKinds = everything),
                needs = review.ifEmpty { listOf(proposals) }, peers = listOf(proposals) + review)) else emptyList()
            ProtocolPlaybook("council", listOf(proposals) + review + synthesis)
        }
        is Protocol.Pipeline -> {
            val groups = mutableListOf<TurnGroup>()
            for ((index, stage) in stages.withIndex()) {
                val previous = listOfNotNull(groups.lastOrNull())
                val visible = if (stage.seesPeers) previous else emptyList()
                groups += TurnGroup(index + 1, stage.kind, listOf(stage.agent), stage.instruction,
                    if (stage.seesPeers) Visibility.Shared.copy(peerKinds = everything) else Visibility.Blind,
                    needs = previous, peers = visible, rootPeers = index == 0 && stage.seesPeers)
            }
            ProtocolPlaybook("pipeline", groups)
        }
        is Protocol.Planned -> ProtocolPlaybook("plan", listOf(
            TurnGroup(0, EventKind.Note, listOf(planner), planningInstruction(participants), Visibility.Shared),
        ))
        is Protocol.Graph -> error("Authored workflows have their own playbook template")
    }
}
