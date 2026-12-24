@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanRelation
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.target
import dev.shibasis.reaktor.conductor.workspace.taskgraph.describe
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.work.graph.Snapshot
import kotlinx.serialization.json.JsonPrimitive

object PlanIds {
    fun plan(thread: String): String = thread
    fun part(thread: String, item: String): String = "$thread parts $item"
    fun code(thread: String): String = "$thread code"
    fun item(thread: String, item: String): String = "$thread#$item"
    fun ref(thread: String, ref: String): String = "$thread ref $ref"
}

object PlanPorts {
    const val After = "after "
    const val ReplacedBy = "replaced by"
    fun after(id: String): String = "$After$id"
    fun refIn(ref: String): String = "in $ref"
    fun relations(item: PlanItem, targets: Set<String>): List<Pair<String, PlanRelation>> {
        val taken = (item.after.map(::after) + item.refs + ReplacedBy).toMutableSet()
        val labels = item.relations.groupingBy { it.label }.eachCount()
        return item.relations.filter { it.to in targets && it.to != item.id }.map { relation ->
            val port = (if (labels.getValue(relation.label) > 1) "${relation.label} ${relation.to}" else relation.label)
                .let { if (it in taken) "${relation.label} → ${relation.to}" else it }.also(taken::add)
            port to relation
        }
    }
}

object PlanItemNode {
    val ItemType = PlanPortType("PlanItemNode")
}

data class PlanPortType(val type: String)

object PlanGraph {
    fun shape(plans: List<WorkPlan>, code: Boolean = true, links: (String) -> List<String> = { emptyList() }): GraphShape {
        val scopes = arrayListOf(ScopeShape("plans", "Plans"))
        val nodes = ArrayList<NodeShape>()
        val wires = ArrayList<WireShape>()
        val itemType = PlanItemNode.ItemType.type
        val refType = "ReaktorRefNode"
        for (plan in plans) {
            val thread = plan.thread
            val root = PlanIds.plan(thread)
            scopes.add(ScopeShape(root, plan.title, "plans"))
            val items = plan.items.associateBy { it.id }
            val containers = plan.items.mapNotNullTo(HashSet()) { it.parent }.intersect(items.keys)
            val parts = LinkedHashMap<String, String>()
            fun scopeOf(id: String?, seen: Set<String> = emptySet()): String {
                val item = id?.let(items::get)?.takeUnless { it.id in seen } ?: return root
                parts[item.id]?.let { return it }
                val parent = scopeOf(item.parent, seen + item.id)
                val scope = PlanIds.part(thread, item.id)
                scopes.add(ScopeShape(scope, item.title, parent))
                parts[item.id] = scope
                return scope
            }
            val linked = if (code) plan.linked(links) else emptyMap()
            val codeScope = PlanIds.code(thread)
            val signals = PlanSignals.of(plan)
            for (item in plan.items) {
                val id = PlanIds.item(thread, item.id)
                val scope = scopeOf(if (item.id in containers) item.id else item.parent)
                val connected = buildList {
                    item.after.filter(items::containsKey).forEach { add(WireShape(id, PlanPorts.after(it), PlanIds.item(thread, it), it, itemType)) }
                    item.replacement?.takeIf(items::containsKey)?.let { add(WireShape(id, PlanPorts.ReplacedBy, PlanIds.item(thread, it), it, itemType)) }
                    PlanPorts.relations(item, items.keys).forEach { (port, relation) ->
                        add(WireShape(id, port, PlanIds.item(thread, relation.to), relation.to, itemType))
                    }
                    item.refs.filter(linked::containsKey).forEach { add(WireShape(id, it, PlanIds.ref(thread, it), it, refType)) }
                }
                nodes.add(NodeShape(id, scope, item.title, itemType, NodeKind.Workflow,
                    ports = ports(item.id, itemType, connected), attributes = itemAttributes(plan, item, signals[item.id].orEmpty())))
                wires.addAll(connected)
            }
            if (linked.isNotEmpty()) scopes.add(ScopeShape(codeScope, "In Reaktor", root))
            for ((ref, targets) in linked) {
                val id = PlanIds.ref(thread, ref)
                val kind = ref.substringBefore(':')
                val target = ref.substringAfter(':')
                val label = if (kind in setOf("file", "module")) target.substringAfterLast('/') else target
                val nodeKind = when (kind) {
                    "graph" -> NodeKind.Container
                    "op" -> NodeKind.Service
                    "module" -> NodeKind.Store
                    else -> NodeKind.External
                }
                val connected = targets.map { WireShape(id, PlanPorts.refIn(it), PlanIds.ref(thread, it), it, refType) }
                val attributes = mapOf("ref" to ref, "link" to kind, "plan" to thread) + listOfNotNull(explore(kind, target)?.let { "explore" to it })
                nodes.add(NodeShape(id, codeScope, label, refType, nodeKind, ports = ports(ref, refType, connected), attributes = attributes))
                wires.addAll(connected)
            }
        }
        val incoming = wires.groupingBy { it.provider }.eachCount()
        val rank = nodes.withIndex().associate { it.value.id to it.index }
        return GraphShape(scopes, nodes.map { node ->
            val count = incoming[node.id] ?: 0
            node.copy(ports = node.ports.map { port ->
                if (port.provides && count > 0) port.copy(wiring = PortWiring.Connected, connections = count) else port
            })
        }, wires.sortedWith(compareBy({ rank[it.consumer] }, { it.consumerPort })), emptyList())
    }

    private fun ports(provider: String, type: String, wires: List<WireShape>): List<PortShape> =
        listOf(PortShape(provider, type, true, PortWiring.Unused)) +
            wires.map { PortShape(it.consumerPort, it.type, false, PortWiring.Connected, 1) }

    private fun WorkPlan.linked(links: (String) -> List<String>): Map<String, List<String>> = buildMap {
        val queue = ArrayDeque(items.flatMap { it.refs }.filter { PlanPeople.actor(it) == null }.distinct().map { it to 0 })
        while (queue.isNotEmpty()) {
            val (ref, depth) = queue.removeFirst()
            if (ref in this) continue
            val targets = if (depth < 2) links(ref).filter { it != ref }.distinct() else emptyList()
            put(ref, targets)
            targets.forEach { queue.addLast(it to depth + 1) }
        }
    }

    private fun explore(kind: String, target: String): String? {
        val value = JsonPrimitive(target.trim()).toString()
        return when (kind) {
            "symbol" -> """atlas_query {"from":{"name":$value},"follow":[{"rel":"references","dir":"in"}]}"""
            "graph" -> """atlas_query {"preset":"explain","from":{"name":$value}}"""
            "file" -> """atlas_read {"path":$value,"part":"outline"}"""
            "op" -> """kernel {"operation":"operation.describe","arguments":{"operation":$value}}"""
            else -> null
        }
    }

    private fun itemAttributes(plan: WorkPlan, item: PlanItem, signals: Map<String, String>): Map<String, String> =
    buildMap {
            put("plan", plan.thread); put("item", item.id); put("kind", item.kind.label); put("status", plan.state(item.id).label); put("priority", item.priority.name)
            put("face", "prose")
            if (item.reason.isNotBlank()) put("reason", item.reason)
            item.replacement?.let { put("replacement", it) }
            plan.parts(item.id).map { plan.state(it.id) }.filter { it != PlanStatus.Dropped }.takeIf { it.isNotEmpty() }?.let { open ->
                put("parts", "${open.count { it == PlanStatus.Done }} of ${open.size} done")
            }
            item.seat?.let(plan::seat)?.let { put("seat", "${it.profile} · ${it.id}") }
            item.by?.let { put("by", it.name) }
            PlanPeople.names(PlanPeople.of(item))?.let { put("people", it) }
            if (item.detail.isNotBlank()) put("detail", item.detail.take(300))
            putAll(signals)
        }

}

fun WorkPlan.toGraphShape(): GraphShape = PlanGraph.shape(listOf(this))

fun Snapshot.toGraphShape(threads: Set<String>, code: Boolean = true, links: (String) -> List<String> = { emptyList() }): GraphShape {
    return PlanGraph.shape(PlanData.documents(this).filter { (_, _, document) -> document.metadata.thread in threads }
        .map { (_, _, document) -> document.project(this) }.toList(), code, links)
}

@InternalWorkGraphApi
fun GraphShape.stable(ids: Map<String, String>): GraphShape {
    fun stable(id: String) = ids[id] ?: id
    val rank = ids.values.withIndex().associate { it.value to it.index }
    fun rank(id: String) = rank[id] ?: Int.MAX_VALUE
    return copy(
        scopes = scopes.map { it.copy(id = stable(it.id), parent = it.parent?.let(::stable), container = it.container?.let(::stable), backStack = it.backStack.map(::stable)) }
            .sortedBy { rank(it.id) },
        nodes = nodes.map { it.copy(id = stable(it.id), scope = stable(it.scope), attachedTo = it.attachedTo?.let(::stable)) }.sortedBy { rank(it.id) },
        wires = wires.map { it.copy(consumer = stable(it.consumer), provider = stable(it.provider)) }.sortedWith(compareBy({ rank(it.consumer) }, { it.consumerPort })),
        routes = routes.map { it.copy(from = stable(it.from), to = stable(it.to)) },
    )
}
