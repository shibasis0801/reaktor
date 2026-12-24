package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.Lanes
import dev.shibasis.reaktor.blueprint.inner
import dev.shibasis.reaktor.graph.core.Digraph

class AppGraphOrder private constructor(val digraph: Digraph, private val card: (String) -> String?) {
    private val implied = digraph.implied.toHashSet()

    fun implied(wire: Wire): Boolean {
        val from = card(wire.provider) ?: return false
        val to = card(wire.consumer) ?: return false
        return (from to to) in implied
    }

    fun columns(group: BlueprintGroup): BlueprintGroup {
        val nodes = group.nodes.map { node -> node.inner?.let { node.copy(group = columns(it)) } ?: node }
        val members = nodes.map(::leaves)
        val ranks = digraph.columns(members)
        if (nodes.all { it.inner != null } && ranks.all { it == 0 }) {
            val owner = members.flatMapIndexed { index, ids -> ids.map { it to index } }.toMap()
            val cyclic = digraph.components.any { component ->
                component.asSequence().mapNotNull(owner::get).distinct().take(2).count() > 1
            }
            if (!cyclic) return group.copy(nodes = nodes)
        }
        return group.copy(nodes = nodes.mapIndexed { index, node -> node.copy(lane = ranks[index]) }, lanes = Lanes.Ranks)
    }

    private fun leaves(node: BlueprintNode): List<String> = node.inner?.nodes?.flatMap(::leaves) ?: listOf(node.id)

    companion object {
        private const val ContainerIn = "\u0000in:"
        private const val ContainerOut = "\u0000out:"

        fun of(graph: AppGraph, after: String, hidden: Set<String> = emptySet(), card: (String) -> String?): AppGraphOrder {
            val proxies = containerProxies(graph, card, hidden)
            val edges = buildList {
                proxies.forEach { (proxyId, members) ->
                    val enter = "$ContainerIn$proxyId"
                    val exit = "$ContainerOut$proxyId"
                    members.forEach { member ->
                        add(enter to member)
                        add(member to exit)
                    }
                }
                graph.wires.filter { it.consumerPort.startsWith(after) }.forEach { wire ->
                    val from = card(wire.provider) ?: "$ContainerOut${wire.provider}".takeIf { wire.provider in proxies }
                    val to = card(wire.consumer) ?: "$ContainerIn${wire.consumer}".takeIf { wire.consumer in proxies }
                    if (from != null && to != null && from != to) add(from to to)
                }
            }
            return AppGraphOrder(Digraph(emptyList(), edges), card)
        }

        private fun containerProxies(graph: AppGraph, card: (String) -> String?, hidden: Set<String>): Map<String, Set<String>> {
            if (hidden.isEmpty()) return emptyMap()
            val membersByScope = HashMap<String, LinkedHashSet<String>>()
            graph.nodes.values.forEach { node ->
                val shown = card(node.id) ?: return@forEach
                graph.scopePath(node.scope).forEach { scope ->
                    membersByScope.getOrPut(scope.id) { LinkedHashSet() } += shown
                }
            }
            return buildMap {
                hidden.forEach { id ->
                    if (card(id) != null) return@forEach
                    val node = graph[id] ?: return@forEach
                    if (node.scope == graph.root.id) return@forEach
                    val members = membersByScope[node.scope]?.takeIf { it.isNotEmpty() } ?: return@forEach
                    put(id, members)
                }
            }
        }

        fun nest(graph: AppGraph, groups: List<BlueprintGroup>): List<BlueprintGroup> {
            val byScope = groups.associateBy { it.key.removePrefix(FeaturePrefix) }
            fun holder(scope: String): String? = generateSequence(graph.scopes[scope]?.parent) { graph.scopes[it]?.parent }.firstOrNull { it in byScope }
            val children = byScope.keys.groupBy(::holder)
            fun build(scope: String): BlueprintGroup {
                val group = byScope.getValue(scope)
                return group.copy(nodes = group.nodes + children[scope].orEmpty().map { child -> build(child).let { BlueprintNode(it.key, 0, group = it) } })
            }
            return children[null].orEmpty().map(::build)
        }

        private const val FeaturePrefix = "feature:"
    }
}
