package dev.shibasis.reaktor.blueprint.routing

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.LinkPart

/** One region's boxes and the wires that run between them. */
internal data class RouteScene(val boxes: List<RouteBox>, val requests: List<RouteRequest>, val bounds: RouteBox?) {
    fun router(options: RouteOptions) = BlueprintEdgeRouter(boxes, options, bounds)
}

/** Solved regions, kept so that a change in one region does not route the others again. */
class RouteMemo(private val limit: Int = 64) {
    private val solved = LinkedHashMap<RouteScene, List<EdgeRoute>>()

    internal fun recall(scene: RouteScene): List<EdgeRoute>? = solved[scene]

    internal fun keep(scene: RouteScene, routes: List<EdgeRoute>) {
        if (solved.size >= limit) solved.remove(solved.keys.first())
        solved[scene] = routes
    }
}

/** The scenes a layout's wires need, and how their answers become links again. */
internal class RouteWork(
    private val edges: List<BlueprintEdge>,
    private val trunks: List<Trunk>,
    scenes: List<RouteScene>,
) {
    val scenes = scenes.filter { it.requests.isNotEmpty() }

    fun links(solved: List<EdgeRoute>): List<Link> {
        val routes = solved.associateBy(EdgeRoute::id)
        return trunks.flatMap { trunk -> trunk(trunk, routes.getValue(trunk.key.id)) } +
            edges.flatMap { edge -> pieces(edge, routes) }
    }

    private fun pieces(edge: BlueprintEdge, routes: Map<String, EdgeRoute>): List<Link> {
        val out = LayoutRouter.departure(edge.id)
        val into = LayoutRouter.arrival(edge.id)
        val whole = routes[edge.id] ?: return listOf(
            link(edge, out, routes.getValue(out).points, LinkPart.Departure),
            link(edge, into, routes.getValue(into).let { it.arrival.ifEmpty { it.points } }, LinkPart.Arrival),
        )
        if (whole.tier != RouteTier.Stub) return listOf(link(edge, edge.id, whole.points, LinkPart.Whole))
        return listOf(
            link(edge, out, whole.points, LinkPart.CutStart),
            link(edge, into, whole.arrival, LinkPart.CutEnd),
        )
    }

    private fun link(edge: BlueprintEdge, id: String, points: List<Pair<Double, Double>>, part: LinkPart) = Link(
        id = id,
        from = edge.from,
        to = edge.to,
        fromPort = edge.fromPort,
        toPort = edge.toPort,
        kind = edge.kind,
        members = listOf(edge.id),
        points = points,
        cross = part == LinkPart.Departure || part == LinkPart.Arrival,
        reversed = edge.reversed,
        family = edge.family,
        part = part,
    )

    private fun trunk(trunk: Trunk, route: EdgeRoute): List<Link> {
        val line = Link(
            id = trunk.key.id,
            from = trunk.key.from,
            to = trunk.key.to,
            fromPort = null,
            toPort = null,
            kind = LinkKind.Wire,
            members = trunk.members,
            points = route.points,
            cross = true,
            family = trunk.key.family,
            part = LinkPart.Trunk,
        )
        if (route.tier != RouteTier.Stub) return listOf(line)
        return listOf(line, line.copy(id = LayoutRouter.arrival(line.id), points = route.arrival))
    }
}
