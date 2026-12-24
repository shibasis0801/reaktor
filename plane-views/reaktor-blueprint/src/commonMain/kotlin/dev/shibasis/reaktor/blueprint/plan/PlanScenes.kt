package dev.shibasis.reaktor.blueprint.plan

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.Lanes
import dev.shibasis.reaktor.blueprint.LayoutOptions
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.PinSpec
import dev.shibasis.reaktor.blueprint.layout.LayeredFrameLayouter
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors

object PlanScenes {
    const val INPUT_PORT = "after"
    const val OUTPUT_PORT = "leads"
    const val PORT_TYPE = "plan-item"

    fun project(
        input: PlanSceneInput,
        colors: MachineSignalColors = MachineSignalColors.Board,
    ): PlanProjection = PlanProjectionBuilder(input, colors).build()

    fun layout(
        input: PlanSceneInput,
        aspect: Double = 1.6,
        colors: MachineSignalColors = MachineSignalColors.Board,
    ): BlueprintLayout<String> {
        val projection = project(input, colors)
        return BlueprintEngine.layout(
            key = input.plan,
            groups = projection.groups,
            edges = projection.edges,
            aspect = aspect,
            layouter = LayeredFrameLayouter,
            options = LayoutOptions(packed = true, bundles = true),
        )
    }
}

private class PlanProjectionBuilder(
    private val input: PlanSceneInput,
    private val colors: MachineSignalColors,
) {
    private val visibleItems = input.items.filter { input.includeDropped || it.status != PlanNodeStatus.Dropped }
    private val byKey = visibleItems.associateBy { it.key }
    private val childrenByParent = visibleItems.groupBy { item -> item.parent?.takeIf { it in byKey } }
    private val containerKeys = visibleItems
        .filter { it.kind == PlanNodeKind.Component || childrenByParent[it.key].orEmpty().isNotEmpty() }
        .mapTo(linkedSetOf()) { it.key }
    private val leafKeys = visibleItems.mapNotNullTo(linkedSetOf()) { item ->
        item.key.takeIf { it !in containerKeys }
    }
    private val edges = buildEdges(input.links, leafKeys)
    private val hasIncoming = edges.mapTo(hashSetOf()) { it.to }
    private val hasOutgoing = edges.mapTo(hashSetOf()) { it.from }
    private val leafNodes = ArrayList<BlueprintNode>(leafKeys.size)
    private val visiting = hashSetOf<String>()

    fun build(): PlanProjection {
        val rootNodes = childrenByParent[null].orEmpty().map(::buildNode)
        val rootGroup = BlueprintGroup(
            key = "plan:${input.plan}",
            label = input.title.ifBlank { input.plan },
            nodes = rootNodes,
            lanes = Lanes.Ranks,
            wrap = true,
        )
        val shades = visibleItems.associate { item ->
            item.key to PlanNodeShading.forItem(item, interactive = false, colors = colors)
        }
        return PlanProjection(
            nodes = leafNodes,
            edges = edges,
            groups = listOf(rootGroup),
            shades = shades,
        )
    }

    private fun buildNode(item: PlanSceneItem): BlueprintNode {
        val children = childrenByParent[item.key].orEmpty()
        if (item.key in containerKeys && visiting.add(item.key)) {
            val childNodes = children.map(::buildNode)
            visiting.remove(item.key)
            val group = BlueprintGroup(
                key = item.key,
                label = item.title,
                nodes = childNodes,
                detail = listOfNotNull(item.subtitle.takeIf { it.isNotBlank() }),
                muted = item.muted || item.status == PlanNodeStatus.Dropped,
                lanes = Lanes.Ranks,
            )
            return BlueprintNode(
                id = item.key,
                lane = laneOf(item.status),
                group = group,
            )
        }
        val inputs = if (item.key in hasIncoming) {
            listOf(PinSpec(PlanScenes.INPUT_PORT, PlanScenes.PORT_TYPE, PortWiring.Connected))
        } else {
            emptyList()
        }
        val outputs = if (item.key in hasOutgoing) {
            listOf(PinSpec(PlanScenes.OUTPUT_PORT, PlanScenes.PORT_TYPE, PortWiring.Connected))
        } else {
            emptyList()
        }
        val leaf = BlueprintNode(
            id = item.key,
            lane = laneOf(item.status),
            inputs = inputs,
            outputs = outputs,
        )
        leafNodes += leaf
        return leaf
    }

    private fun buildEdges(links: List<PlanSceneLink>, leaves: Set<String>): List<BlueprintEdge> {
        val byId = LinkedHashMap<String, BlueprintEdge>(links.size)
        for (link in links) {
            if (link.from == link.to || link.from !in leaves || link.to !in leaves) continue
            val id = "${link.family}:${link.from}>${link.to}"
            val existing = byId[id]
            val kind = if (link.waits || existing?.kind == LinkKind.Route) LinkKind.Route else LinkKind.Wire
            if (existing == null || existing.kind != kind) {
                byId[id] = BlueprintEdge(
                    id = id,
                    from = link.from,
                    to = link.to,
                    fromPort = PlanScenes.OUTPUT_PORT,
                    toPort = PlanScenes.INPUT_PORT,
                    kind = kind,
                    family = link.family,
                )
            }
        }
        return byId.values.toList()
    }

    private fun laneOf(status: PlanNodeStatus): Int = when (status) {
        PlanNodeStatus.Done -> 0
        PlanNodeStatus.Doing -> 1
        PlanNodeStatus.Check -> 2
        PlanNodeStatus.Todo -> 3
        PlanNodeStatus.Dropped -> 4
    }
}
