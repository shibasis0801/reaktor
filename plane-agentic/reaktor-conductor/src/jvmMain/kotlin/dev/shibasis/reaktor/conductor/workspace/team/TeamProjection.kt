@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace.team

import dev.shibasis.reaktor.conductor.workspace.AgentProfile
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.runtime
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape

class TeamProjection internal constructor(private val shape: GraphShape) {
    fun blueprintShape(): GraphShape = shape
}

object VariantNode {
    fun key(variant: String, node: String): String = "$variant/$node"
}

fun AgentTeam.shape(
    profiles: (String) -> AgentProfile? = { null },
    project: (TeamProjection) -> GraphShape = TeamProjection::blueprintShape,
): GraphShape = project(TeamProjection(TeamLedger.of(this).team().renderTeam(profiles)))

fun AgentTeam.topologiesShape(project: (TeamProjection) -> GraphShape = TeamProjection::blueprintShape): GraphShape {
    val scopes = listOf(ScopeShape("topologies", "Topologies")) +
        library.map { ScopeShape("topology ${it.id}", it.title, "topologies") }
    val nodes = library.flatMap { topology ->
        topology.nodes.mapIndexed { index, node ->
            val scope = "topology ${topology.id}"
            NodeShape("topology node ${topology.id}/${node.key}", scope, node.name, "TopologyNodeView", NodeKind.Actor,
                attributes = nodeAttributes(topology, node, index) + ("variants" to variantsOf(topology.id).size.toString()) +
                    if (custom(topology.id)) mapOf("custom" to "true") else emptyMap())
        }
    }
    val wires = library.flatMap { topology ->
        val prefix = "topology node ${topology.id}/"
        topology.wires(prefix)
    }
    return project(TeamProjection(shape(scopes, nodes, wires)))
}

private fun AgentTeam.renderTeam(profiles: (String) -> AgentProfile?): GraphShape {
    fun groupScope(key: String) = "team group $key"
    val roots = listOf(ScopeShape("team", "Team"))
    val groupScopes = groups.map { ScopeShape(groupScope(it.key), it.title, it.parent?.let(::groupScope) ?: "team") }
    val bound = variants.mapNotNull { variant -> topology(variant)?.let { variant to it } }
    val variantScopes = bound.map { (variant, _) -> ScopeShape("team variant ${variant.key}", variant.title, "team") }
    val members = active.map { member ->
        val profile = profiles(member.profile)
        val group = groupOf(member.profile)
        val attributes = buildMap {
            put("profile", member.profile)
            put("face", "prose")
            profile?.let(AgentLabel::tuple)?.let { tuple ->
                put("tuple", tuple.label)
                putTuple(tuple)
                tuple.role?.let { put("role", it) }
            }
            profile?.contextId?.let { put("contextId", it) }
            member.memory?.let { put("memory", it.name.lowercase()) }
            group?.let {
                put("group", it.key)
                put("groupPath", groupPathLabel(it.key))
                it.parent?.let { parent -> put("parentGroup", parent) }
            }
            member.by?.let { put("by", it.name) }
        }
        NodeShape("team member ${member.profile}", group?.key?.let(::groupScope) ?: "team", profile?.name ?: member.profile,
            "TeamMemberNode", NodeKind.Actor, attributes = attributes)
    }
    val variantNodes = bound.flatMap { (variant, topology) ->
        topology.nodes.mapIndexed { index, node ->
            val pick = variant.model(node.key)
            val agent = variant.agents[node.key]
            val key = VariantNode.key(variant.key, node.key)
            val attributes = nodeAttributes(topology, node, index) + buildMap {
                put("node", key)
                put("variant", variant.key)
                agent?.let { put("agent", it) }
                pick?.let { put("pick", it.key) }
                if (variant.nodePrompts[node.key].orEmpty().isNotBlank()) put("prompted", "true")
                val tuple = agent?.let(profiles)?.let(AgentLabel::tuple)
                    ?: pick?.let { AgentLabel.tuple(it.runtime, it.variant.effort, null, it.variant.model) }
                tuple?.let { putTuple(it) }
            }
            NodeShape("team node $key", "team variant ${variant.key}", node.name, "VariantNode", NodeKind.Actor, attributes = attributes)
        }
    }
    val repeated = links.groupingBy { it.from to it.kind }.eachCount()
    val memberWires = links.map { link ->
        val port = if (repeated.getValue(link.from to link.kind) > 1) "${link.kind.label} ${link.to}" else link.kind.label
        WireShape("team member ${link.from}", port, "team member ${link.to}", link.to, "Agent")
    }
    return shape(roots + groupScopes + variantScopes, members + variantNodes,
        memberWires + bound.flatMap { (variant, topology) -> topology.wires("team node ${variant.key}/") })
}

private fun nodeAttributes(topology: Topology, node: TopologyNode, index: Int) = mapOf(
    "topology" to topology.id, "topologyNode" to node.key, "order" to index.toString(), "face" to "prose",
)

private fun MutableMap<String, String>.putTuple(tuple: AgentTuple) {
    tuple.family?.let { put("family", it) }
    tuple.effort?.let { put("effort", it) }
    tuple.model?.let { put("model", it) }
}

private fun Topology.wires(prefix: String) = edges.map { WireShape(prefix + it.to, port(it), prefix + it.from, "output", "Node") }

private fun shape(scopes: List<ScopeShape>, nodes: List<NodeShape>, wires: List<WireShape>): GraphShape {
    val consumed = wires.groupBy { it.consumer }
    val provided = wires.groupBy { it.provider }
    return GraphShape(scopes, nodes.map { node ->
        val uses = provided[node.id].orEmpty()
        val member = node.type == "TeamMemberNode"
        val output = if (member) node.attributes.getValue("profile") else "output"
        val type = if (member) "Agent" else "Node"
        node.copy(ports = listOf(PortShape(output, type, true, if (uses.isEmpty()) PortWiring.Unused else PortWiring.Connected, uses.size)) +
            consumed[node.id].orEmpty().map { PortShape(it.consumerPort, it.type, false, PortWiring.Connected, 1) })
    }, wires, emptyList())
}
