package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.state.StateMachine

/**
 * Navigation depth for collapsing and expanding scopes in a layered system graph.
 *
 * Depth changes are explicit navigation choices and never derived from camera magnification.
 */
enum class ScopeDepth(
    val label: String,
    val summary: String,
) {
    Overview("Overview", "Top-level scopes and subsystems collapsed with boundary ports"),
    Subsystems("Subsystems", "Depth-2 subsystems expanded with external boundary stubs"),
    Detailed("All nodes", "Full leaf nodes, contracts, and ports"),
    ;

    fun drillDown(): ScopeDepth = when (this) {
        Overview -> Subsystems
        Subsystems -> Detailed
        Detailed -> Detailed
    }

    fun stepUp(): ScopeDepth = when (this) {
        Overview -> Overview
        Subsystems -> Overview
        Detailed -> Subsystems
    }
}

object ScopeDepthMachine : StateMachine<ScopeDepth>(
    states = ScopeDepth.entries,
    entry = setOf(ScopeDepth.Overview, ScopeDepth.Subsystems, ScopeDepth.Detailed),
    finals = emptySet(),
    name = "ScopeDepthMachine",
) {
    val showOverview by move(ScopeDepth.entries.toSet(), into = ScopeDepth.Overview)
    val showSubsystems by move(ScopeDepth.entries.toSet(), into = ScopeDepth.Subsystems)
    val showDetailed by move(ScopeDepth.entries.toSet(), into = ScopeDepth.Detailed)
}

data class ScopeBreadcrumb(
    val scopeId: String?,
    val label: String,
    val depth: ScopeDepth,
)

object ScopeProjection {
    const val SummaryWirePrefix = "scope:"
    const val ExternalScopeId = "scope:external"
    const val ExternalNodePrefix = "scope:ext:"
    private const val SmallScopeNodeThreshold = 12
    private const val MaxBoundaryPortsPerSide = 8

    fun detailFor(depth: ScopeDepth): Detail = when (depth) {
        ScopeDepth.Overview -> Detail.Standard
        ScopeDepth.Subsystems -> Detail.Standard
        ScopeDepth.Detailed -> Detail.Ports
    }

    fun project(graph: AppGraph, depth: ScopeDepth, scopeId: String? = null): AppGraph {
        val activeScope = scopeId?.takeIf { it in graph.scopes && it != graph.root.id }
        if (activeScope != null) return projectScoped(graph, depth, activeScope)
        return when (depth) {
            ScopeDepth.Detailed -> graph
            ScopeDepth.Subsystems -> projectSubsystems(graph)
            ScopeDepth.Overview -> projectOverview(graph)
        }
    }

    fun drillTarget(
        graph: AppGraph,
        currentDepth: ScopeDepth,
        currentScopeId: String?,
        clickedId: String,
    ): Pair<ScopeDepth, String?>? {
        if (clickedId.startsWith(ExternalNodePrefix)) {
            val externalScope = clickedId.removePrefix(ExternalNodePrefix)
            if (externalScope !in graph.scopes || externalScope == graph.root.id) return null
            return jumpDepthFor(graph, externalScope) to externalScope
        }
        val normalized = clickedId.removePrefix("feature:")
        val targetScope = normalized.takeIf { it in graph.scopes && it != graph.root.id }
            ?: graph[clickedId]?.scope?.takeIf { it in graph.scopes && it != graph.root.id }
        if (currentDepth == ScopeDepth.Detailed && (targetScope == null || targetScope == currentScopeId)) {
            return null
        }
        if (targetScope == null) {
            val next = currentDepth.drillDown()
            return if (next == currentDepth) null else next to currentScopeId
        }
        val members = nodesInsideScope(graph, targetScope)
        if (members.isEmpty()) return null
        return nextDepthForScope(graph, currentDepth, currentScopeId, targetScope, members) to targetScope
    }

    fun breadcrumbs(graph: AppGraph, depth: ScopeDepth, scopeId: String?): List<ScopeBreadcrumb> {
        val crumbs = ArrayList<ScopeBreadcrumb>()
        val rootLabel = graph.root.label.ifBlank { "System" }
        crumbs += ScopeBreadcrumb(scopeId = null, label = rootLabel, depth = ScopeDepth.Overview)
        val activeScope = scopeId?.takeIf { it in graph.scopes && it != graph.root.id }
        if (activeScope == null) {
            if (depth != ScopeDepth.Overview) {
                crumbs += ScopeBreadcrumb(scopeId = null, label = depth.label, depth = depth)
            }
            return crumbs
        }
        val path = meaningfulScopePath(graph, activeScope)
        path.forEachIndexed { index, scope ->
            val crumbDepth = if (index == 0) ScopeDepth.Subsystems else ScopeDepth.Detailed
            crumbs += ScopeBreadcrumb(scope.id, scope.label.ifBlank { scope.id }, crumbDepth)
        }
        val last = crumbs.lastOrNull() ?: return crumbs
        if (depth.ordinal > last.depth.ordinal) {
            crumbs += ScopeBreadcrumb(activeScope, depth.label, depth)
        } else if (last.scopeId == activeScope && last.depth != depth) {
            crumbs[crumbs.lastIndex] = last.copy(depth = depth)
        }
        return crumbs
    }

    fun summaryLabel(wire: Wire): String? {
        if (!wire.id.startsWith(SummaryWirePrefix)) return null
        val port = wire.providerPort.trim()
        val isGeneric = port.isEmpty() || port.equals("out", ignoreCase = true) || port.equals("in", ignoreCase = true)
        return if (!isGeneric) port else wire.type.trim().takeIf { it.isNotEmpty() }
    }

    private fun jumpDepthFor(graph: AppGraph, scopeId: String): ScopeDepth {
        val depth = meaningfulScopePath(graph, scopeId).size
        return if (depth <= 1) ScopeDepth.Subsystems else ScopeDepth.Detailed
    }

    private fun nextDepthForScope(
        graph: AppGraph,
        currentDepth: ScopeDepth,
        currentScopeId: String?,
        targetScope: String,
        members: List<NodeShape>,
    ): ScopeDepth {
        if (currentDepth == ScopeDepth.Subsystems || targetScope == currentScopeId) {
            return ScopeDepth.Detailed
        }
        val targetDepth = meaningfulScopePath(graph, targetScope).size + 1
        val childBuckets = members.map { resolveScopeBucketFor(graph, it.scope, targetDepth).id }.toSet()
        return if (childBuckets.size <= 1 && members.size <= SmallScopeNodeThreshold) {
            ScopeDepth.Detailed
        } else {
            ScopeDepth.Subsystems
        }
    }

    private fun projectOverview(graph: AppGraph): AppGraph {
        val scopeOwners = resolveScopeBuckets(graph, depthLimit = 1)
        return collapseByScopeBucket(
            graph = graph,
            scopeOwners = scopeOwners,
            depth = ScopeDepth.Overview,
            preserveParentBoundaries = false,
        )
    }

    private fun projectSubsystems(graph: AppGraph): AppGraph {
        val scopeOwners = resolveScopeBuckets(graph, depthLimit = 2)
        return collapseByScopeBucket(
            graph = graph,
            scopeOwners = scopeOwners,
            depth = ScopeDepth.Subsystems,
            preserveParentBoundaries = true,
        )
    }

    private fun projectScoped(graph: AppGraph, depth: ScopeDepth, scopeId: String): AppGraph {
        val insideNodes = nodesInsideScope(graph, scopeId)
        if (insideNodes.isEmpty()) return project(graph, depth, scopeId = null)
        val scopeShape = graph.scopes[scopeId] ?: return project(graph, depth, scopeId = null)
        val insideIds = insideNodes.mapTo(HashSet()) { it.id }
        val insideGraph = extractInsideGraph(graph, scopeId, insideNodes, insideIds)
        val projectedInside = projectInsideGraph(graph, insideGraph, scopeShape, depth)
        val boundary = collectExternalBoundary(graph, insideIds, depth)
        if (boundary.grouped.isEmpty()) return projectedInside
        return attachExternalBoundary(graph, projectedInside, insideNodes, insideIds, boundary, depth)
    }

    private fun extractInsideGraph(
        graph: AppGraph,
        scopeId: String,
        insideNodes: List<NodeShape>,
        insideIds: Set<String>,
    ): AppGraph {
        val insideScopes = LinkedHashSet<String>()
        insideScopes += graph.root.id
        insideScopes += scopeId
        insideNodes.forEach { node ->
            graph.scopePath(node.scope).forEach { insideScopes += it.id }
        }
        val scopes = graph.shape.scopes.filter { it.id in insideScopes }.map { scope ->
            if (scope.id == scopeId) scope.copy(parent = graph.root.id) else scope
        }
        val wires = graph.wires
            .filter { it.provider in insideIds && it.consumer in insideIds }
            .map { it.toWireShape() }
        val routes = graph.shape.routes.filter { it.from in insideIds && it.to in insideIds }
        return AppGraph(
            GraphShape(scopes, insideNodes, wires, routes, graph.shape.definitionDigest),
            graph.source,
            graph.takenAtMillis,
        )
    }

    private fun projectInsideGraph(
        fullGraph: AppGraph,
        insideGraph: AppGraph,
        scopeShape: ScopeShape,
        depth: ScopeDepth,
    ): AppGraph {
        if (depth == ScopeDepth.Detailed) return insideGraph
        val wrappedRoot = insideGraph.scopes[scopeShape.id]
        val skippedAsWrapper = wrappedRoot != null && isSyntheticWrapper(insideGraph, wrappedRoot, 1, 3)
        val targetDepth = if (skippedAsWrapper) 1 else 2
        val owners = resolveScopeBuckets(insideGraph, depthLimit = targetDepth)
        val distinctBuckets = insideGraph.nodes.values.mapTo(HashSet()) { owners[it.scope]?.id ?: insideGraph.root.id }
        if (distinctBuckets.size <= 1 && insideGraph.nodes.size <= SmallScopeNodeThreshold) {
            return insideGraph
        }
        return collapseByScopeBucket(
            graph = insideGraph,
            scopeOwners = owners,
            depth = depth,
            preserveParentBoundaries = true,
            rootBoundaryScope = scopeShape.copy(parent = fullGraph.root.id),
        )
    }

    private data class ExternalBoundary(
        val grouped: Map<String, List<NodeShape>>,
        val scopes: Map<String, ScopeShape>,
        val edgeCounts: Map<String, Int>,
    )

    private fun collectExternalBoundary(
        graph: AppGraph,
        insideIds: Set<String>,
        depth: ScopeDepth,
    ): ExternalBoundary {
        val limit = if (depth == ScopeDepth.Overview) 1 else 2
        val buckets = resolveScopeBuckets(graph, depthLimit = limit)
        val grouped = LinkedHashMap<String, MutableList<NodeShape>>()
        val scopes = LinkedHashMap<String, ScopeShape>()
        val edgeCounts = HashMap<String, Int>()
        val seenNodes = HashSet<String>()
        for (wire in graph.wires) {
            val providerIn = wire.provider in insideIds
            val consumerIn = wire.consumer in insideIds
            if (providerIn == consumerIn) continue
            val externalId = if (providerIn) wire.consumer else wire.provider
            val externalNode = graph[externalId] ?: continue
            val bucket = buckets[externalNode.scope] ?: graph.root
            edgeCounts[bucket.id] = (edgeCounts[bucket.id] ?: 0) + 1
            if (seenNodes.add(externalId)) {
                scopes[bucket.id] = bucket
                grouped.getOrPut(bucket.id) { ArrayList() }.add(externalNode)
            }
        }
        return ExternalBoundary(grouped, scopes, edgeCounts)
    }

    private fun attachExternalBoundary(
        fullGraph: AppGraph,
        projectedInside: AppGraph,
        insideNodes: List<NodeShape>,
        insideIds: Set<String>,
        boundary: ExternalBoundary,
        depth: ScopeDepth,
    ): AppGraph {
        val insideMap = mapInsideToProjected(fullGraph, projectedInside, insideNodes)
        val externalMap = HashMap<String, String>()
        val externalLabels = disambiguateLabels(fullGraph, boundary.scopes)
        val pairWires = collectBoundaryWires(fullGraph, insideIds, insideMap, boundary, externalMap)
        val wireList = pairWires.map { (pair, wires) ->
            buildAggregatedWire(pair.first, pair.second, wires, fullGraph.nodes, "${SummaryWirePrefix}ext:${pair.first}>${pair.second}")
        }
        val stubPorts = synthesizePortsByNode(wireList)
        val stubNodes = buildExternalStubNodes(fullGraph, boundary, externalLabels, stubPorts, depth)
        val updatedInsideNodes = appendBoundaryPorts(projectedInside.shape.nodes, stubPorts)
        val scopes = projectedInside.shape.scopes + ScopeShape(ExternalScopeId, "External boundary", parent = fullGraph.root.id)
        return AppGraph(
            GraphShape(
                scopes = scopes,
                nodes = updatedInsideNodes + stubNodes,
                wires = projectedInside.shape.wires + wireList,
                routes = projectedInside.shape.routes,
                definitionDigest = fullGraph.shape.definitionDigest,
            ),
            fullGraph.source,
            fullGraph.takenAtMillis,
        )
    }

    private fun mapInsideToProjected(
        fullGraph: AppGraph,
        projectedInside: AppGraph,
        insideNodes: List<NodeShape>,
    ): Map<String, String> {
        val result = HashMap<String, String>(insideNodes.size * 2)
        for (original in insideNodes) {
            if (original.id in projectedInside.nodes) {
                result[original.id] = original.id
            } else {
                val matched = projectedInside.nodes.values.firstOrNull { candidate ->
                    val candidateScope = candidate.attributes["scopeId"] ?: candidate.id
                    candidateScope == original.scope || fullGraph.scopePath(original.scope).any { it.id == candidateScope }
                }
                if (matched != null) result[original.id] = matched.id
            }
        }
        return result
    }

    private fun collectBoundaryWires(
        graph: AppGraph,
        insideIds: Set<String>,
        insideMap: Map<String, String>,
        boundary: ExternalBoundary,
        externalMap: MutableMap<String, String>,
    ): Map<Pair<String, String>, List<Wire>> {
        boundary.grouped.forEach { (bucketId, members) ->
            val stubId = "$ExternalNodePrefix$bucketId"
            members.forEach { externalMap[it.id] = stubId }
        }
        val pairWires = LinkedHashMap<Pair<String, String>, MutableList<Wire>>()
        for (wire in graph.wires) {
            val providerIn = wire.provider in insideIds
            val consumerIn = wire.consumer in insideIds
            if (providerIn == consumerIn) continue
            val from = if (providerIn) insideMap[wire.provider] else externalMap[wire.provider]
            val to = if (consumerIn) insideMap[wire.consumer] else externalMap[wire.consumer]
            if (from != null && to != null && from != to) {
                pairWires.getOrPut(from to to) { ArrayList() }.add(wire)
            }
        }
        return pairWires
    }

    private fun buildExternalStubNodes(
        graph: AppGraph,
        boundary: ExternalBoundary,
        labels: Map<String, String>,
        portsByNode: Map<String, List<PortShape>>,
        depth: ScopeDepth,
    ): List<NodeShape> = boundary.grouped.map { (bucketId, members) ->
        val stubId = "$ExternalNodePrefix$bucketId"
        val label = labels[bucketId] ?: members.first().label
        val edges = boundary.edgeCounts[bucketId] ?: 1
        val edgeWord = if (edges == 1) "edge" else "edges"
        val metrics = summarizeMembers(graph, members, externalEdges = edges)
        NodeShape(
            id = stubId,
            label = label,
            type = "↗ $edges $edgeWord → $label",
            kind = NodeKind.External,
            scope = ExternalScopeId,
            ports = portsByNode[stubId].orEmpty(),
            attributes = metrics.toAttributes(bucketId, depth, external = true),
        )
    }

    private fun collapseByScopeBucket(
        graph: AppGraph,
        scopeOwners: Map<String, ScopeShape>,
        depth: ScopeDepth,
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
        grouped.forEach { (bucketId, members) -> members.forEach { nodeToBucket[it.id] = bucketId } }
        val wireSummary = aggregateBucketWires(graph, nodeToBucket)
        val boundaries = buildParentBoundaries(graph, grouped.keys, preserveParentBoundaries, rootBoundaryScope)
        val labels = disambiguateLabels(graph, bucketScopes)
        val portsByBucket = synthesizePortsByNode(wireSummary.wires)
        val projectedNodes = grouped.map { (bucketId, members) ->
            buildCollapsedCard(
                graph = graph,
                bucketId = bucketId,
                label = labels.getValue(bucketId),
                members = members,
                boundaryScope = boundaries.scopeFor(bucketId, rootBoundaryScope, graph.root.id),
                internalWires = wireSummary.internalCounts[bucketId] ?: 0,
                externalWires = wireSummary.externalCounts[bucketId] ?: 0,
                ports = portsByBucket[bucketId].orEmpty(),
                depth = depth,
            )
        }
        val scopes = buildList {
            add(graph.root)
            addAll(boundaries.kept.values)
        }
        return AppGraph(
            GraphShape(scopes, projectedNodes, wireSummary.wires, emptyList(), graph.shape.definitionDigest),
            graph.source,
            graph.takenAtMillis,
        )
    }

    private data class BucketWireSummary(
        val wires: List<WireShape>,
        val internalCounts: Map<String, Int>,
        val externalCounts: Map<String, Int>,
    )

    private fun aggregateBucketWires(graph: AppGraph, nodeToBucket: Map<String, String>): BucketWireSummary {
        val internalCounts = HashMap<String, Int>()
        val externalCounts = HashMap<String, Int>()
        val pairWires = LinkedHashMap<Pair<String, String>, MutableList<Wire>>()
        for (wire in graph.wires) {
            val from = nodeToBucket[wire.provider] ?: continue
            val to = nodeToBucket[wire.consumer] ?: continue
            if (from == to) {
                internalCounts[from] = (internalCounts[from] ?: 0) + 1
            } else {
                externalCounts[from] = (externalCounts[from] ?: 0) + 1
                externalCounts[to] = (externalCounts[to] ?: 0) + 1
                pairWires.getOrPut(from to to) { ArrayList() }.add(wire)
            }
        }
        val aggregated = pairWires.map { (pair, wires) ->
            buildAggregatedWire(pair.first, pair.second, wires, graph.nodes, "${SummaryWirePrefix}${pair.first}>${pair.second}")
        }
        return BucketWireSummary(aggregated, internalCounts, externalCounts)
    }

    private data class ParentBoundaries(
        val kept: Map<String, ScopeShape>,
        val bucketParent: Map<String, ScopeShape>,
    ) {
        fun scopeFor(bucketId: String, rootBoundary: ScopeShape?, rootId: String): String =
            bucketParent[bucketId]?.takeIf { it.id in kept }?.id
                ?: rootBoundary?.id?.takeIf { it in kept }
                ?: rootId
    }

    private fun buildParentBoundaries(
        graph: AppGraph,
        bucketIds: Set<String>,
        preserveParentBoundaries: Boolean,
        rootBoundaryScope: ScopeShape?,
    ): ParentBoundaries {
        val kept = LinkedHashMap<String, ScopeShape>()
        val bucketParent = HashMap<String, ScopeShape>()
        if (rootBoundaryScope != null && rootBoundaryScope.id != graph.root.id) {
            kept[rootBoundaryScope.id] = rootBoundaryScope.copy(parent = graph.root.id)
        }
        if (!preserveParentBoundaries) return ParentBoundaries(kept, bucketParent)
        val systemOwners = resolveScopeBuckets(graph, depthLimit = 1)
        val parentCounts = HashMap<String, Int>()
        for (bucketId in bucketIds) {
            val parent = systemOwners[bucketId] ?: continue
            if (parent.id != bucketId && parent.id != graph.root.id) {
                bucketParent[bucketId] = parent
                parentCounts[parent.id] = (parentCounts[parent.id] ?: 0) + 1
            }
        }
        for (parent in bucketParent.values) {
            if ((parentCounts[parent.id] ?: 0) >= 2 && parent.id !in kept) {
                val ownerId = rootBoundaryScope?.id?.takeIf { it != parent.id } ?: graph.root.id
                kept[parent.id] = ScopeShape(parent.id, parent.label, parent = ownerId)
            }
        }
        return ParentBoundaries(kept, bucketParent)
    }

    private data class ScopeMetrics(
        val nodeCount: Int,
        val kindsSummary: String,
        val problemCount: Int,
        val liveSummary: String,
        val stubCount: Int,
        val internalWires: Int = 0,
    ) {
        fun toAttributes(scopeId: String, depth: ScopeDepth, external: Boolean): Map<String, String> = buildMap {
            put("scopeId", scopeId)
            put("scopeDepth", depth.name)
            put("scopeExternal", external.toString())
            put("scopeNodeCount", nodeCount.toString())
            put("scopeKinds", kindsSummary)
            put("scopeProblems", problemCount.toString())
            put("scopeLiveRps", liveSummary)
            put("scopeStubs", stubCount.toString())
            put("scopeInternalWires", internalWires.toString())
        }
    }

    private fun summarizeMembers(
        graph: AppGraph,
        members: List<NodeShape>,
        externalEdges: Int,
        internalWires: Int = 0,
    ): ScopeMetrics {
        val kinds = members.groupingBy { shortKindLabel(it.kind) }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(3)
            .joinToString(" · ") { (kind, count) -> "$count $kind" }
        val problems = members.sumOf { member ->
            val unmatched = graph.ports(member).count { !it.provides && it.wiring == PortWiring.Unmatched }
            val failure = if ("islandFailure" in member.attributes) 1 else 0
            val coverage = if (!member.attributes["coverageFindings"].isNullOrBlank()) 1 else 0
            unmatched + failure + coverage
        }
        val rpsTotal = members.sumOf { it.attributes["liveRps"]?.toDoubleOrNull() ?: 0.0 }
        val observedCount = members.count {
            "observationSource" in it.attributes ||
                it.attributes["truth"] == "Source + Live" ||
                it.attributes["truth"] == "Observed" ||
                it.attributes["truth"] == "Live only"
        }
        val liveSummary = when {
            rpsTotal > 0.0 -> "${(rpsTotal * 10).toInt() / 10.0} rps"
            observedCount > 0 -> "$observedCount live"
            else -> "0"
        }
        return ScopeMetrics(members.size, kinds, problems, liveSummary, externalEdges, internalWires)
    }

    private fun buildCollapsedCard(
        graph: AppGraph,
        bucketId: String,
        label: String,
        members: List<NodeShape>,
        boundaryScope: String,
        internalWires: Int,
        externalWires: Int,
        ports: List<PortShape>,
        depth: ScopeDepth,
    ): NodeShape {
        val metrics = summarizeMembers(graph, members, externalWires, internalWires)
        val dominantKind = resolveCollapsedKind(members)
        val typeLine = buildString {
            append("${members.size} ${if (members.size == 1) "node" else "nodes"}")
            if (metrics.kindsSummary.isNotBlank() && members.size > 1) append(" · ${metrics.kindsSummary}")
            if (metrics.problemCount > 0) append(" · ${metrics.problemCount} warn")
        }
        return NodeShape(
            id = bucketId,
            label = label,
            type = typeLine,
            kind = dominantKind,
            scope = boundaryScope,
            ports = ports,
            attributes = metrics.toAttributes(bucketId, depth, external = false),
        )
    }

    private fun resolveCollapsedKind(members: List<NodeShape>): NodeKind {
        if (members.size == 1) return members.single().kind
        if (members.all { it.kind == NodeKind.Store }) return NodeKind.Store
        if (members.all { it.kind == NodeKind.Screen || it.kind == NodeKind.Route }) return NodeKind.Screen
        return NodeKind.Container
    }

    private fun shortKindLabel(kind: NodeKind): String = when (kind) {
        NodeKind.Service -> "svc"
        NodeKind.Store -> "store"
        NodeKind.Screen -> "screen"
        NodeKind.Route -> "route"
        NodeKind.Actor -> "actor"
        NodeKind.Workflow -> "flow"
        NodeKind.Interactor -> "interactor"
        NodeKind.Controller -> "ctrl"
        NodeKind.Schedule -> "cron"
        NodeKind.Container -> "scope"
        NodeKind.External -> "ext"
        NodeKind.Node -> "node"
    }

    private fun synthesizePortsByNode(wires: List<WireShape>): Map<String, List<PortShape>> {
        val grouped = LinkedHashMap<String, MutableList<PortShape>>()
        for (wire in wires) {
            grouped.getOrPut(wire.provider) { ArrayList() }
                .add(PortShape(wire.providerPort, wire.type, provides = true, wiring = PortWiring.Connected, connections = 1))
            grouped.getOrPut(wire.consumer) { ArrayList() }
                .add(PortShape(wire.consumerPort, wire.type, provides = false, wiring = PortWiring.Connected, connections = 1))
        }
        return grouped.mapValues { (_, list) ->
            val merged = list.groupBy { it.key to it.provides }.values.map { duplicates ->
                duplicates.first().copy(connections = duplicates.size)
            }
            val (provides, consumes) = merged.partition { it.provides }
            provides.take(MaxBoundaryPortsPerSide) + consumes.take(MaxBoundaryPortsPerSide)
        }
    }

    private fun appendBoundaryPorts(
        nodes: List<NodeShape>,
        boundaryPorts: Map<String, List<PortShape>>,
    ): List<NodeShape> = nodes.map { node ->
        val extra = boundaryPorts[node.id].orEmpty()
        if (extra.isEmpty()) {
            node
        } else {
            val existing = node.ports.mapTo(HashSet()) { it.key to it.provides }
            val additions = extra.filter { (it.key to it.provides) !in existing }
            if (additions.isEmpty()) node else node.copy(ports = node.ports + additions)
        }
    }

    private fun nodesInsideScope(graph: AppGraph, scopeId: String): List<NodeShape> {
        val matching = graph.scopes.keys.filterTo(HashSet()) { candidate ->
            candidate == scopeId || graph.scopePath(candidate).any { it.id == scopeId }
        }
        return graph.nodes.values.filter { it.scope in matching }
    }

    private fun meaningfulScopePath(graph: AppGraph, scopeId: String): List<ScopeShape> {
        val path = graph.scopePath(scopeId)
        return path.filterIndexed { index, scope ->
            scope.id != graph.root.id && (index == path.lastIndex || !isSyntheticWrapper(graph, scope, index, path.size))
        }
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
        val meaningful = path.filterIndexed { index, scope -> !isSyntheticWrapper(graph, scope, index, path.size) }
        return if (meaningful.isEmpty()) path.last() else meaningful[minOf(targetIndex, meaningful.lastIndex)]
    }

    private fun resolveScopeBuckets(graph: AppGraph, depthLimit: Int): Map<String, ScopeShape> =
        graph.scopes.keys.associateWith { scopeId -> resolveScopeBucketFor(graph, scopeId, depthLimit) }

    private fun disambiguateLabels(
        graph: AppGraph,
        bucketScopes: Map<String, ScopeShape>,
    ): Map<String, String> {
        val rawLabels = bucketScopes.mapValues { (id, scope) -> scope.label.ifBlank { id } }
        val duplicates = rawLabels.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (duplicates.isEmpty()) return rawLabels
        val paths = bucketScopes.keys.associateWith { id ->
            meaningfulScopePath(graph, id).map { it.label.ifBlank { it.id } }
        }
        val resolved = LinkedHashMap<String, String>(bucketScopes.size * 2)
        for ((id, raw) in rawLabels) {
            if (raw !in duplicates) {
                resolved[id] = raw
            } else {
                val parts = paths[id].orEmpty()
                resolved[id] = parts.takeLast(minOf(2, parts.size)).distinct().joinToString(" / ").ifBlank { raw }
            }
        }
        return resolveRemainingCollisions(resolved)
    }

    private fun resolveRemainingCollisions(labels: MutableMap<String, String>): Map<String, String> {
        val collisions = labels.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (collisions.isEmpty()) return labels
        for ((id, label) in labels.entries.toList()) {
            if (label !in collisions) continue
            val suffix = id.substringAfterLast(':').substringAfterLast('/')
            if (suffix.isNotBlank() && suffix != label) labels[id] = "$label ($suffix)"
        }
        return labels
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
            val protocol = classifyWireProtocol(wire, nodes)
            counts[protocol] = (counts[protocol] ?: 0) + 1
        }
        val ranked = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        val dominant = ranked.firstOrNull()?.key ?: "Uses"
        val total = wires.size
        val summary = when {
            total <= 1 -> dominant
            ranked.size == 1 || ranked[0].value >= (total * 2) / 3 -> "$dominant · $total"
            else -> "${ranked[0].key} · ${ranked[0].value} + ${total - ranked[0].value}"
        }
        return WireShape(
            provider = from,
            providerPort = summary,
            consumer = to,
            consumerPort = dominant.lowercase(),
            type = summary,
            sourceId = sourceId,
        )
    }

    private fun classifyWireProtocol(wire: Wire, nodes: Map<String, NodeShape>): String {
        val blob = "${wire.type} ${wire.providerPort} ${wire.consumerPort}".lowercase()
        val isStore = nodes[wire.provider]?.kind == NodeKind.Store || nodes[wire.consumer]?.kind == NodeKind.Store
        return matchProtocolKeyword(blob)
            ?: if (isStore) "Data" else cleanWireType(wire.type)
    }

    private fun matchProtocolKeyword(blob: String): String? = when {
        SqlTokens.any { it in blob } -> "SQL"
        HttpTokens.any { it in blob } -> "HTTP"
        RpcTokens.any { it in blob } -> "RPC"
        QueueTokens.any { it in blob } -> "Queue"
        StorageTokens.any { it in blob } -> "Storage"
        AuthTokens.any { it in blob } -> "Auth"
        BindTokens.any { it in blob } -> "Bind"
        NavTokens.any { it in blob } -> "Nav"
        else -> null
    }

    private fun cleanWireType(rawType: String): String {
        val cleaned = rawType.removePrefix("call:").substringAfterLast(':').substringAfterLast('.').trim()
        return when {
            cleaned.isBlank() || cleaned.lowercase() in GenericWireLabels -> "Uses"
            cleaned.equals("call", ignoreCase = true) -> "Call"
            cleaned.length <= 12 -> cleaned
            else -> "RPC"
        }
    }

    private fun Wire.toWireShape(): WireShape = WireShape(
        consumer = consumer,
        consumerPort = consumerPort,
        provider = provider,
        providerPort = providerPort,
        type = type,
        sourceId = id,
        condition = condition,
    )

    private val SqlTokens = listOf("sql", "postgres", "sqlite", "database", "reads ·", "writes ·", "table", "query")
    private val HttpTokens = listOf("http", "https", "rest", "webhook", "fetch", "endpoint")
    private val RpcTokens = listOf("grpc", "rpc")
    private val QueueTokens = listOf("queue", "topic", "stream", "kafka", "pubsub", "event", "dispatch")
    private val StorageTokens = listOf("r2", "s3", "bucket", "blob", "storage", "kv", "cache", "redis")
    private val AuthTokens = listOf("auth", "token", "oauth", "jwt", "session")
    private val BindTokens = listOf("bind", "secret", "env", "config")
    private val NavTokens = listOf("nav", "route", "screen")
    private val GenericWireLabels = setOf("link", "wire", "relation", "dependency", "unknown")
}
