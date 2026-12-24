package dev.shibasis.reaktor.blueprint.graph

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.state.StateMachine

/**
 * Explicit C4 architectural abstraction levels.
 *
 * View level changes are ALWAYS menu- or shortcut-driven and NEVER derived from camera zoom.
 */
enum class C4Level(
    val label: String,
    val shortcutDigit: Int,
    val summary: String,
) {
    System("System", 1, "Top-level systems and external boundaries"),
    Container("Container", 2, "Deployable services, stores, and runtime containers"),
    Component("Component", 3, "Architectural components, actors, interactors, and screens"),
    Code("Code", 4, "Full node, contract, and port wiring"),
    ;

    fun drillDown(): C4Level = when (this) {
        System -> Container
        Container -> Component
        Component -> Code
        Code -> Code
    }

    fun stepUp(): C4Level = when (this) {
        System -> System
        Container -> System
        Component -> Container
        Code -> Component
    }
}

class GraphLevelStep(val level: C4Level, private val onLevel: (C4Level) -> Unit) {
    val rises: Boolean get() = level.stepUp() != level

    fun rise(): Boolean {
        val up = level.stepUp()
        if (up == level) return false
        onLevel(up)
        return true
    }
}

val LocalGraphLevel: ProvidableCompositionLocal<GraphLevelStep?> = compositionLocalOf { null }

object C4ViewMachine : StateMachine<C4Level>(
    states = C4Level.entries,
    entry = setOf(C4Level.Code, C4Level.System, C4Level.Container, C4Level.Component),
    finals = emptySet(),
    name = "C4ViewMachine",
) {
    val showSystem by move(C4Level.entries.toSet(), into = C4Level.System)
    val showContainer by move(C4Level.entries.toSet(), into = C4Level.Container)
    val showComponent by move(C4Level.entries.toSet(), into = C4Level.Component)
    val showCode by move(C4Level.entries.toSet(), into = C4Level.Code)
}

data class C4Breadcrumb(
    val label: String,
    val level: C4Level,
    val scopeId: String? = null,
)

object C4Projection {
    private const val ComponentDepthLimit = 3
    private const val ComponentCollapseThreshold = 4
    private const val DenseComponentCollapseThreshold = 2
    private const val DenseGraphNodeThreshold = 60
    const val SummaryWirePrefix = "c4:"

    fun detailFor(level: C4Level): Detail = when (level) {
        C4Level.System -> Detail.Islands
        C4Level.Container -> Detail.Compact
        C4Level.Component -> Detail.Standard
        C4Level.Code -> Detail.Ports
    }

    fun project(graph: AppGraph, level: C4Level, scopeId: String? = null): AppGraph {
        val activeScope = scopeId?.takeIf { it in graph.scopes && it != graph.root.id }
        if (activeScope != null) return projectScoped(graph, level, activeScope)
        return when (level) {
            C4Level.Code -> graph
            C4Level.Component -> projectComponent(graph)
            C4Level.Container -> projectContainer(graph)
            C4Level.System -> projectSystem(graph)
        }
    }

    fun breadcrumbs(graph: AppGraph, level: C4Level, scopeId: String? = null): List<C4Breadcrumb> {
        val crumbs = ArrayList<C4Breadcrumb>()
        crumbs += C4Breadcrumb(C4Level.System.label, C4Level.System, null)
        val activeScope = scopeId?.takeIf { it in graph.scopes && it != graph.root.id }
        if (activeScope == null) {
            if (level != C4Level.System) {
                crumbs += C4Breadcrumb(level.label, level, null)
            }
            return crumbs
        }
        val path = graph.scopePath(activeScope)
        val meaningful = path.filterIndexed { index, scope ->
            index == path.lastIndex || !isSyntheticWrapper(graph, scope, index, path.size)
        }.filter { it.id != graph.root.id }
        meaningful.forEachIndexed { index, scope ->
            val crumbLevel = when (index) {
                0 -> C4Level.Container
                1 -> C4Level.Component
                else -> C4Level.Code
            }
            crumbs += C4Breadcrumb(scope.label.ifBlank { scope.id }, crumbLevel, scope.id)
        }
        val last = crumbs.lastOrNull()
        if (last != null && level.ordinal > last.level.ordinal) {
            crumbs += C4Breadcrumb(level.label, level, activeScope)
        } else if (last != null && last.scopeId == activeScope && last.level != level) {
            crumbs[crumbs.lastIndex] = last.copy(level = level)
        }
        return crumbs
    }

    fun drillTarget(
        baseGraph: AppGraph,
        projectedGraph: AppGraph,
        currentLevel: C4Level,
        nodeId: String,
    ): Pair<C4Level, String?>? {
        val node = projectedGraph[nodeId]
        val targetScope = node?.attributes?.get("c4ScopeId")?.takeIf { it in baseGraph.scopes }
            ?: nodeId.takeIf { it in baseGraph.scopes && it != baseGraph.root.id }
            ?: node?.scope?.takeIf { it in baseGraph.scopes && it != baseGraph.root.id }
        if (node?.attributes?.get("c4External") == "true" && targetScope != null) {
            val depth = meaningfulDepth(baseGraph, targetScope)
            val jumpLevel = when {
                depth <= 1 -> C4Level.Container
                depth == 2 -> C4Level.Component
                else -> C4Level.Code
            }
            return jumpLevel to targetScope
        }
        if (currentLevel == C4Level.Code) return null
        if (targetScope == null) return currentLevel.drillDown() to null
        val membersInScope = nodesInsideScope(baseGraph, targetScope)
        if (membersInScope.isEmpty()) return null
        val nextLevel = currentLevel.drillDown()
        if (nextLevel == C4Level.Container) {
            val childBuckets = membersInScope.map { resolveScopeBucketFor(baseGraph, it.scope, depthLimit = 2).id }.toSet()
            if (childBuckets.size <= 1 && membersInScope.size <= 12) {
                return C4Level.Code to targetScope
            }
            if (childBuckets.size <= 1) {
                return C4Level.Component to targetScope
            }
        } else if (nextLevel == C4Level.Component && membersInScope.size <= 10) {
            return C4Level.Code to targetScope
        }
        return nextLevel to targetScope
    }

    fun summaryLabel(wire: Wire): String? {
        if (!wire.id.startsWith(SummaryWirePrefix)) return null
        val port = wire.providerPort.trim()
        if (port.isNotEmpty() && !port.equals("out", ignoreCase = true) && !port.equals("in", ignoreCase = true)) {
            return port
        }
        val type = wire.type.trim()
        return type.takeIf { it.isNotEmpty() }
    }

    private fun projectScoped(graph: AppGraph, level: C4Level, scopeId: String): AppGraph {
        if (level == C4Level.System) return projectSystem(graph)
        val insideNodes = nodesInsideScope(graph, scopeId)
        if (insideNodes.isEmpty()) return project(graph, level, scopeId = null)
        val insideIds = insideNodes.mapTo(HashSet()) { it.id }
        val insideScopes = LinkedHashSet<String>()
        insideScopes += graph.root.id
        insideScopes += scopeId
        insideNodes.forEach { node ->
            graph.scopePath(node.scope).forEach { insideScopes += it.id }
        }
        val scopeShape = graph.scopes[scopeId] ?: return project(graph, level, scopeId = null)

        // Collect 1-hop external connections so drilled-in views preserve system boundary context.
        val externalBuckets = resolveScopeBuckets(graph, depthLimit = if (level == C4Level.Container) 1 else 2)
        val externalGrouped = LinkedHashMap<String, MutableList<NodeShape>>()
        val externalScopes = LinkedHashMap<String, ScopeShape>()
        val externalNodeToStub = HashMap<String, String>()
        val touchedExternal = LinkedHashSet<String>()
        for (wire in graph.wires) {
            val providerIn = wire.provider in insideIds
            val consumerIn = wire.consumer in insideIds
            if (providerIn == consumerIn) continue
            val externalId = if (providerIn) wire.consumer else wire.provider
            if (touchedExternal.add(externalId)) {
                val externalNode = graph[externalId] ?: continue
                val bucket = externalBuckets[externalNode.scope] ?: graph.root
                externalScopes[bucket.id] = bucket
                externalGrouped.getOrPut(bucket.id) { ArrayList() }.add(externalNode)
            }
        }

        // Project the inside subgraph at the requested C4 level.
        val insideSubScopes = graph.shape.scopes.filter { it.id in insideScopes }.map { s ->
            if (s.id == scopeId) s.copy(parent = graph.root.id) else s
        }
        val insideSubWires = graph.wires.filter { it.provider in insideIds && it.consumer in insideIds }.map { wire ->
            WireShape(
                consumer = wire.consumer,
                consumerPort = wire.consumerPort,
                provider = wire.provider,
                providerPort = wire.providerPort,
                type = wire.type,
                sourceId = wire.id,
                condition = wire.condition,
            )
        }
        val insideGraph = AppGraph(
            GraphShape(
                scopes = insideSubScopes,
                nodes = insideNodes,
                wires = insideSubWires,
                routes = graph.shape.routes.filter { it.from in insideIds && it.to in insideIds },
                definitionDigest = graph.shape.definitionDigest,
            ),
            graph.source,
            graph.takenAtMillis,
        )
        val projectedInside = when (level) {
            C4Level.Code -> insideGraph
            C4Level.Component -> projectComponent(insideGraph, forceScopeBoundary = scopeId)
            C4Level.Container -> {
                val depth = meaningfulDepth(graph, scopeId)
                val targetDepth = (depth + 1).coerceAtLeast(2)
                val owners = resolveScopeBuckets(insideGraph, depthLimit = targetDepth)
                collapseByScopeBucket(
                    graph = insideGraph,
                    scopeOwners = owners,
                    kind = NodeKind.Container,
                    level = C4Level.Container,
                    preserveParentBoundaries = true,
                    rootBoundaryScope = scopeShape.copy(parent = graph.root.id),
                )
            }
            C4Level.System -> projectSystem(graph)
        }
        if (externalGrouped.isEmpty()) return projectedInside

        // Map original inside node IDs to their projected IDs inside projectedInside.
        val insideOriginalToProjected = HashMap<String, String>(insideNodes.size * 2)
        val projectedById = projectedInside.nodes
        for (original in insideNodes) {
            if (original.id in projectedById) {
                insideOriginalToProjected[original.id] = original.id
            } else {
                val matched = projectedInside.nodes.values.firstOrNull { candidate ->
                    val candidateScope = candidate.attributes["c4ScopeId"] ?: candidate.id
                    candidateScope == original.scope || graph.scopePath(original.scope).any { it.id == candidateScope }
                }
                if (matched != null) insideOriginalToProjected[original.id] = matched.id
            }
        }

        val externalLabels = disambiguateLabels(graph, externalScopes)
        val externalStubNodes = ArrayList<NodeShape>()
        val externalScopeId = "c4:external"
        for ((bucketId, members) in externalGrouped) {
            val stubId = "c4:ext:$bucketId"
            members.forEach { externalNodeToStub[it.id] = stubId }
            val label = externalLabels[bucketId] ?: members.first().label
            val dominantKind = members.groupingBy { it.kind }.eachCount()
                .entries.maxWith(compareBy<Map.Entry<NodeKind, Int>>({ it.value }, { -it.key.ordinal })).key
            externalStubNodes += NodeShape(
                id = stubId,
                label = label,
                type = "External · ${members.size} ${if (members.size == 1) "node" else "nodes"}",
                kind = dominantKind,
                scope = externalScopeId,
                attributes = mapOf(
                    "c4Members" to members.size.toString(),
                    "c4ScopeId" to bucketId,
                    "c4External" to "true",
                    "c4Level" to level.name,
                ),
            )
        }

        val boundaryPairWires = LinkedHashMap<Pair<String, String>, MutableList<Wire>>()
        for (wire in graph.wires) {
            val providerIn = wire.provider in insideIds
            val consumerIn = wire.consumer in insideIds
            if (providerIn == consumerIn) continue
            val from = if (providerIn) insideOriginalToProjected[wire.provider] else externalNodeToStub[wire.provider]
            val to = if (consumerIn) insideOriginalToProjected[wire.consumer] else externalNodeToStub[wire.consumer]
            if (from == null || to == null || from == to) continue
            boundaryPairWires.getOrPut(from to to) { ArrayList() }.add(wire)
        }
        val boundaryWires = boundaryPairWires.map { (pair, wires) ->
            val (from, to) = pair
            buildAggregatedWire(from, to, wires, graph.nodes, sourceId = "c4:ext:$from>$to")
        }

        val combinedScopes = projectedInside.shape.scopes + ScopeShape(externalScopeId, "External connections", parent = graph.root.id)
        val combinedNodes = projectedInside.shape.nodes + externalStubNodes
        val combinedWires = projectedInside.shape.wires + boundaryWires
        return AppGraph(
            GraphShape(
                scopes = combinedScopes,
                nodes = combinedNodes,
                wires = combinedWires,
                routes = projectedInside.shape.routes,
                definitionDigest = graph.shape.definitionDigest,
            ),
            graph.source,
            graph.takenAtMillis,
        )
    }

    private fun nodesInsideScope(graph: AppGraph, scopeId: String): List<NodeShape> {
        val matchingScopes = graph.scopes.keys.filter { candidate ->
            candidate == scopeId || graph.scopePath(candidate).any { it.id == scopeId }
        }.toHashSet()
        return graph.nodes.values.filter { it.scope in matchingScopes }
    }

    private fun meaningfulDepth(graph: AppGraph, scopeId: String): Int {
        val path = graph.scopePath(scopeId)
        return path.filterIndexed { idx, scope ->
            idx == path.lastIndex || !isSyntheticWrapper(graph, scope, idx, path.size)
        }.count { it.id != graph.root.id }
    }

    private fun projectComponent(graph: AppGraph, forceScopeBoundary: String? = null): AppGraph {
        val nonRouteNodes = graph.nodes.values.filter { it.kind != NodeKind.Route }
        val collapseThreshold = if (nonRouteNodes.size > DenseGraphNodeThreshold) {
            DenseComponentCollapseThreshold
        } else {
            ComponentCollapseThreshold
        }
        val scopeBuckets = resolveScopeBuckets(graph, depthLimit = ComponentDepthLimit)
        val groupedByScope = LinkedHashMap<String, MutableList<NodeShape>>()
        val bucketScopes = LinkedHashMap<String, ScopeShape>()
        for (node in nonRouteNodes) {
            val owner = scopeBuckets[node.scope] ?: graph.root
            bucketScopes[owner.id] = owner
            groupedByScope.getOrPut(owner.id) { ArrayList() }.add(node)
        }
        val scopeLabels = disambiguateLabels(graph, bucketScopes)
        val nodeToProjected = HashMap<String, String>(nonRouteNodes.size * 2)
        val pendingNodes = ArrayList<Pair<NodeShape, List<NodeShape>>>()
        for ((scopeId, members) in groupedByScope) {
            val hasDeepFolded = members.any { it.scope != scopeId }
            val shouldCollapse = members.size > collapseThreshold ||
                (hasDeepFolded && members.size > 1)
            if (!shouldCollapse) {
                for (member in members) {
                    nodeToProjected[member.id] = member.id
                    pendingNodes += member.copy(
                        scope = scopeId,
                        attributes = member.attributes + mapOf("c4ScopeId" to scopeId, "c4Level" to C4Level.Component.name),
                    ) to listOf(member)
                }
            } else {
                val byRole = members.groupBy { graph.role(it) }
                val scopeLabel = scopeLabels.getValue(scopeId)
                for ((role, roleMembers) in byRole) {
                    if (roleMembers.size == 1) {
                        val sole = roleMembers.single()
                        nodeToProjected[sole.id] = sole.id
                        pendingNodes += sole.copy(
                            scope = scopeId,
                            attributes = sole.attributes + mapOf("c4ScopeId" to scopeId, "c4Level" to C4Level.Component.name),
                        ) to roleMembers
                    } else {
                        val componentId = "c4:component:$scopeId:${role.name.lowercase()}"
                        roleMembers.forEach { nodeToProjected[it.id] = componentId }
                        val dominantKind = roleMembers.groupingBy { it.kind }.eachCount()
                            .entries.maxWith(compareBy<Map.Entry<NodeKind, Int>>({ it.value }, { -it.key.ordinal })).key
                        val label = if (byRole.size == 1) scopeLabel else "$scopeLabel · ${role.label}"
                        val node = NodeShape(
                            id = componentId,
                            label = label,
                            type = "${roleMembers.size} ${role.label.lowercase()}",
                            kind = dominantKind,
                            scope = scopeId,
                            attributes = mapOf(
                                "c4Members" to roleMembers.size.toString(),
                                "c4Role" to role.label,
                                "c4ScopeId" to scopeId,
                                "c4Level" to C4Level.Component.name,
                            ),
                        )
                        pendingNodes += node to roleMembers
                    }
                }
            }
        }
        val internalWires = HashMap<String, Int>()
        val externalWires = HashMap<String, Int>()
        val collapsedPairWires = LinkedHashMap<Pair<String, String>, MutableList<Wire>>()
        val projectedWires = ArrayList<WireShape>()
        for (wire in graph.wires) {
            val from = nodeToProjected[wire.provider] ?: continue
            val to = nodeToProjected[wire.consumer] ?: continue
            if (from == to) {
                if (wire.provider == from && wire.consumer == to) {
                    projectedWires += WireShape(
                        consumer = to,
                        consumerPort = wire.consumerPort,
                        provider = from,
                        providerPort = wire.providerPort,
                        type = wire.type,
                        sourceId = wire.id,
                        condition = wire.condition,
                    )
                } else {
                    internalWires[from] = (internalWires[from] ?: 0) + 1
                }
                continue
            }
            externalWires[from] = (externalWires[from] ?: 0) + 1
            externalWires[to] = (externalWires[to] ?: 0) + 1
            val collapsed = from != wire.provider || to != wire.consumer
            if (!collapsed) {
                projectedWires += WireShape(
                    consumer = to,
                    consumerPort = wire.consumerPort,
                    provider = from,
                    providerPort = wire.providerPort,
                    type = wire.type,
                    sourceId = wire.id,
                    condition = wire.condition,
                )
            } else {
                collapsedPairWires.getOrPut(from to to) { ArrayList() }.add(wire)
            }
        }
        for ((pair, wires) in collapsedPairWires) {
            val (from, to) = pair
            projectedWires += buildAggregatedWire(from, to, wires, graph.nodes, sourceId = "c4:comp:$from>$to")
        }
        val projectedNodes = pendingNodes.map { (node, members) ->
            if (members.size <= 1) node
            else {
                val internal = internalWires[node.id] ?: 0
                val external = externalWires[node.id] ?: 0
                node.copy(
                    attributes = node.attributes + mapOf(
                        "c4Wires" to (internal + external).toString(),
                        "c4InternalWires" to internal.toString(),
                        "c4ExternalWires" to external.toString(),
                    ),
                )
            }
        }
        // Strip synthetic wrappers (such as Compute and data) when they only wrap child scopes.
        val syntheticIds = HashSet<String>()
        for (scope in graph.shape.scopes) {
            if (scope.id == graph.root.id || scope.id == forceScopeBoundary) continue
            if (graph.children[scope.id].isNullOrEmpty()) continue
            val path = graph.scopePath(scope.id)
            val idx = path.indexOfFirst { it.id == scope.id }
            if (idx > 0 && isSyntheticWrapper(graph, scope, idx, path.size + 1)) {
                syntheticIds += scope.id
            }
        }
        val usedScopeIds = LinkedHashSet<String>()
        usedScopeIds += graph.root.id
        if (forceScopeBoundary != null && forceScopeBoundary in graph.scopes) usedScopeIds += forceScopeBoundary
        projectedNodes.forEach { node ->
            graph.scopePath(node.scope).forEach { s ->
                if (s.id !in syntheticIds) usedScopeIds += s.id
            }
        }
        val keptScopes = graph.shape.scopes.filter { it.id in usedScopeIds }.map { scope ->
            var parent = scope.parent
            while (parent != null && parent in syntheticIds) {
                parent = graph.scopes[parent]?.parent
            }
            if (scope.id == graph.root.id) scope else scope.copy(parent = parent ?: graph.root.id)
        }
        val cleanedNodes = projectedNodes.map { node ->
            var scope = node.scope
            while (scope in syntheticIds) {
                scope = graph.scopes[scope]?.parent ?: graph.root.id
            }
            if (scope == node.scope) node else node.copy(scope = scope)
        }
        val shape = GraphShape(
            scopes = keptScopes,
            nodes = cleanedNodes,
            wires = projectedWires,
            routes = emptyList(),
            definitionDigest = graph.shape.definitionDigest,
        )
        return AppGraph(shape, graph.source, graph.takenAtMillis)
    }

    private fun projectContainer(graph: AppGraph): AppGraph {
        val scopeOwners = resolveScopeBuckets(graph, depthLimit = 2)
        return collapseByScopeBucket(
            graph = graph,
            scopeOwners = scopeOwners,
            kind = NodeKind.Container,
            level = C4Level.Container,
            preserveParentBoundaries = true,
        )
    }

    private fun projectSystem(graph: AppGraph): AppGraph {
        val scopeOwners = resolveScopeBuckets(graph, depthLimit = 1)
        return collapseByScopeBucket(
            graph = graph,
            scopeOwners = scopeOwners,
            kind = NodeKind.Container,
            level = C4Level.System,
            preserveParentBoundaries = false,
        )
    }

    private fun isSyntheticWrapper(
        graph: AppGraph,
        scope: ScopeShape,
        indexInPath: Int,
        pathSize: Int,
    ): Boolean {
        if (indexInPath == 0) return true
        if (indexInPath >= pathSize - 1) return false
        val id = scope.id.lowercase()
        val label = scope.label.trim().lowercase()
        if (id == "system" || id == "fused:resources" || label == "compute and data") return true
        val directMembers = graph.members[scope.id].orEmpty()
        val children = graph.children[scope.id].orEmpty()
        return indexInPath == 1 &&
            directMembers.isEmpty() &&
            graph.children[graph.root.id].orEmpty().size == 1 &&
            children.size > 1
    }

    private fun resolveScopeBucketFor(graph: AppGraph, scopeId: String, depthLimit: Int): ScopeShape {
        val targetIndex = (depthLimit - 1).coerceAtLeast(0)
        val path = graph.scopePath(scopeId)
        val meaningful = path.filterIndexed { index, scope ->
            !isSyntheticWrapper(graph, scope, index, path.size)
        }
        return if (meaningful.isEmpty()) path.last()
        else meaningful[minOf(targetIndex, meaningful.lastIndex)]
    }

    private fun resolveScopeBuckets(graph: AppGraph, depthLimit: Int): Map<String, ScopeShape> =
        graph.scopes.keys.associateWith { scopeId -> resolveScopeBucketFor(graph, scopeId, depthLimit) }

    private fun disambiguateLabels(
        graph: AppGraph,
        bucketScopes: Map<String, ScopeShape>,
    ): Map<String, String> {
        val rawLabels = bucketScopes.mapValues { (id, scope) -> scope.label.ifBlank { id } }
        val duplicateLabels = rawLabels.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (duplicateLabels.isEmpty()) return rawLabels
        val paths = bucketScopes.keys.associateWith { bucketId ->
            val full = graph.scopePath(bucketId)
            full.filterIndexed { idx, scope ->
                idx == full.lastIndex || !isSyntheticWrapper(graph, scope, idx, full.size)
            }.map { it.label.ifBlank { it.id } }
        }
        val resolved = HashMap<String, String>(bucketScopes.size * 2)
        val depth = HashMap<String, Int>(bucketScopes.size * 2)
        for ((id, raw) in rawLabels) {
            if (raw !in duplicateLabels) {
                resolved[id] = raw
            } else {
                val parts = paths[id].orEmpty()
                val take = minOf(2, parts.size)
                depth[id] = take
                resolved[id] = parts.takeLast(take).distinct().joinToString(" / ").ifBlank { raw }
            }
        }
        var expanded = true
        while (expanded) {
            expanded = false
            val collisions = resolved.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            if (collisions.isEmpty()) break
            for ((id, label) in resolved.entries.toList()) {
                if (label !in collisions) continue
                val parts = paths[id].orEmpty()
                val current = depth[id] ?: 1
                if (current < parts.size) {
                    val next = current + 1
                    depth[id] = next
                    resolved[id] = parts.takeLast(next).distinct().joinToString(" / ").ifBlank { label }
                    expanded = true
                }
            }
        }
        val finalCollisions = resolved.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (finalCollisions.isNotEmpty()) {
            for ((id, label) in resolved.entries.toList()) {
                if (label in finalCollisions) {
                    val suffix = id.substringAfterLast(':').substringAfterLast('/')
                    if (suffix.isNotBlank() && suffix != label) {
                        resolved[id] = "$label ($suffix)"
                    }
                }
            }
        }
        return resolved
    }

    private fun buildAggregatedWire(
        from: String,
        to: String,
        wires: List<Wire>,
        nodes: Map<String, NodeShape>,
        sourceId: String,
    ): WireShape {
        val counts = LinkedHashMap<String, Int>()
        for (wire in wires) {
            val category = classifyWireProtocol(wire, nodes)
            counts[category] = (counts[category] ?: 0) + 1
        }
        val ranked = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        val dominant = ranked.firstOrNull()?.key ?: "Uses"
        val total = wires.size
        val summary = when {
            total <= 1 -> dominant
            ranked.size == 1 -> "$dominant · $total"
            ranked[0].value >= (total * 2) / 3 -> "$dominant · $total"
            else -> "${ranked[0].key} · ${ranked[0].value} + ${total - ranked[0].value}"
        }
        val targetPort = dominant.lowercase()
        return WireShape(
            provider = from,
            providerPort = summary,
            consumer = to,
            consumerPort = targetPort,
            type = summary,
            sourceId = sourceId,
        )
    }

    private fun classifyWireProtocol(wire: Wire, nodes: Map<String, NodeShape>): String {
        val blob = buildString {
            append(wire.type).append(' ')
            append(wire.providerPort).append(' ')
            append(wire.consumerPort)
        }.lowercase()
        val provider = nodes[wire.provider]
        val consumer = nodes[wire.consumer]
        val isStore = provider?.kind == NodeKind.Store || consumer?.kind == NodeKind.Store
        return when {
            "sql" in blob || "postgres" in blob || "sqlite" in blob || "database" in blob ||
                "reads ·" in blob || "writes ·" in blob || "table" in blob || "query" in blob -> "SQL"
            "http" in blob || "https" in blob || "rest" in blob || "webhook" in blob ||
                "fetch" in blob || "endpoint" in blob -> "HTTP"
            "grpc" in blob || "rpc" in blob -> "RPC"
            "queue" in blob || "topic" in blob || "stream" in blob || "kafka" in blob ||
                "pubsub" in blob || "event" in blob || "dispatch" in blob -> "Queue"
            "r2" in blob || "s3" in blob || "bucket" in blob || "blob" in blob ||
                "storage" in blob || "kv" in blob || "cache" in blob || "redis" in blob -> "Storage"
            "auth" in blob || "token" in blob || "oauth" in blob || "jwt" in blob || "session" in blob -> "Auth"
            "bind" in blob || "secret" in blob || "env" in blob || "config" in blob -> "Bind"
            "nav" in blob || "route" in blob || "screen" in blob -> "Nav"
            isStore -> "Data"
            else -> {
                val cleaned = wire.type
                    .removePrefix("call:")
                    .substringAfterLast(':')
                    .substringAfterLast('.')
                    .trim()
                when {
                    cleaned.isBlank() -> "Uses"
                    cleaned.equals("link", ignoreCase = true) ||
                        cleaned.equals("wire", ignoreCase = true) ||
                        cleaned.equals("relation", ignoreCase = true) ||
                        cleaned.equals("dependency", ignoreCase = true) ||
                        cleaned.equals("unknown", ignoreCase = true) -> "Uses"
                    cleaned.equals("call", ignoreCase = true) -> "Call"
                    cleaned.length <= 12 -> cleaned
                    else -> "RPC"
                }
            }
        }
    }

    private fun collapseByScopeBucket(
        graph: AppGraph,
        scopeOwners: Map<String, ScopeShape>,
        kind: NodeKind,
        level: C4Level,
        preserveParentBoundaries: Boolean,
        rootBoundaryScope: ScopeShape? = null,
    ): AppGraph {
        val grouped = LinkedHashMap<String, MutableList<NodeShape>>()
        val bucketScopes = LinkedHashMap<String, ScopeShape>()
        for (node in graph.nodes.values) {
            val bucket = scopeOwners[node.scope] ?: graph.root
            bucketScopes[bucket.id] = bucket
            grouped.getOrPut(bucket.id) { ArrayList() }.add(node)
        }
        val nodeToBucket = HashMap<String, String>(graph.nodes.size * 2)
        grouped.forEach { (bucketId, members) ->
            members.forEach { nodeToBucket[it.id] = bucketId }
        }
        val labels = disambiguateLabels(graph, bucketScopes)
        val internalWires = HashMap<String, Int>()
        val externalWires = HashMap<String, Int>()
        val pairWires = LinkedHashMap<Pair<String, String>, MutableList<Wire>>()
        for (wire in graph.wires) {
            val from = nodeToBucket[wire.provider] ?: continue
            val to = nodeToBucket[wire.consumer] ?: continue
            if (from == to) {
                internalWires[from] = (internalWires[from] ?: 0) + 1
            } else {
                externalWires[from] = (externalWires[from] ?: 0) + 1
                externalWires[to] = (externalWires[to] ?: 0) + 1
                pairWires.getOrPut(from to to) { ArrayList() }.add(wire)
            }
        }

        // Preserve depth-1 System/Provider boundary frames in Container view whenever a parent groups >= 2 containers.
        val systemOwners = if (preserveParentBoundaries) resolveScopeBuckets(graph, depthLimit = 1) else emptyMap()
        val parentCounts = HashMap<String, Int>()
        val bucketParent = HashMap<String, ScopeShape>()
        if (preserveParentBoundaries) {
            for (bucketId in grouped.keys) {
                val parent = systemOwners[bucketId]
                if (parent != null && parent.id != bucketId && parent.id != graph.root.id) {
                    bucketParent[bucketId] = parent
                    parentCounts[parent.id] = (parentCounts[parent.id] ?: 0) + 1
                }
            }
        }
        val preservedBoundaries = LinkedHashMap<String, ScopeShape>()
        if (rootBoundaryScope != null && rootBoundaryScope.id != graph.root.id) {
            preservedBoundaries[rootBoundaryScope.id] = rootBoundaryScope.copy(parent = graph.root.id)
        }
        if (preserveParentBoundaries) {
            for ((_, parent) in bucketParent) {
                if ((parentCounts[parent.id] ?: 0) >= 2 && parent.id !in preservedBoundaries) {
                    val parentId = if (rootBoundaryScope != null && parent.id != rootBoundaryScope.id) rootBoundaryScope.id else graph.root.id
                    preservedBoundaries[parent.id] = ScopeShape(parent.id, parent.label, parent = parentId)
                }
            }
        }

        val projectedNodes = grouped.map { (bucketId, members) ->
            val internal = internalWires[bucketId] ?: 0
            val external = externalWires[bucketId] ?: 0
            val boundary = bucketParent[bucketId]?.takeIf { it.id in preservedBoundaries }?.id
                ?: rootBoundaryScope?.id?.takeIf { it in preservedBoundaries }
                ?: graph.root.id
            val dominantKind = if (members.size == 1) {
                members.first().kind
            } else {
                val storeCount = members.count { it.kind == NodeKind.Store }
                if (storeCount == members.size) NodeKind.Store else kind
            }
            NodeShape(
                id = bucketId,
                label = labels.getValue(bucketId),
                type = "${members.size} ${if (members.size == 1) "node" else "nodes"}",
                kind = dominantKind,
                scope = boundary,
                attributes = mapOf(
                    "c4Members" to members.size.toString(),
                    "c4Wires" to (internal + external).toString(),
                    "c4InternalWires" to internal.toString(),
                    "c4ExternalWires" to external.toString(),
                    "c4ScopeId" to bucketId,
                    "c4Level" to level.name,
                ),
            )
        }
        val projectedWires = pairWires.map { (pair, wires) ->
            val (from, to) = pair
            buildAggregatedWire(from, to, wires, graph.nodes, sourceId = "c4:$from>$to")
        }
        val keptScopes = buildList {
            add(graph.root)
            addAll(preservedBoundaries.values)
        }
        val shape = GraphShape(
            scopes = keptScopes,
            nodes = projectedNodes,
            wires = projectedWires,
            routes = emptyList(),
            definitionDigest = graph.shape.definitionDigest,
        )
        return AppGraph(shape, graph.source, graph.takenAtMillis)
    }
}
