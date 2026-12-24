package dev.shibasis.reaktor.blueprint.routing

/**
 * Solves wires around boxes. Each wire leaves and arrives on a stub, takes the plainest shape that fits (a straight
 * line, one lane, two lanes, then a bounded search), and shares channels in ordered lanes. A wire with no clear path
 * comes back as [RouteTier.Stub], cut at both ends, rather than crossing a card.
 */
class BlueprintEdgeRouter(
    boxes: List<RouteBox>,
    private val options: RouteOptions = RouteOptions(),
    bounds: RouteBox? = null,
) {
    private val obstacles = RouteObstacles(boxes, options.clearance)
    private val shapes = RouteShapes(obstacles, options, bounds)
    private val search = RouteSearch(obstacles, options, bounds)
    private val lanes = RouteLanes(obstacles, options, bounds)

    fun route(requests: List<RouteRequest>): List<EdgeRoute> = finish(requests.map(::solve))

    /** Same answer as [route], with [pause] called between wires so that a single-threaded host stays responsive. */
    suspend fun route(requests: List<RouteRequest>, pause: suspend () -> Unit): List<EdgeRoute> {
        val solved = requests.map { request -> solve(request).also { pause() } }
        return finish(solved)
    }

    private fun solve(request: RouteRequest): Attempt {
        val from = stub(request.from, request.to)
        val to = stub(request.to, request.from)
        val path = if (from.blocked || to.blocked) null else shapes.solve(from, to) ?: search.solve(from, to)
        return Attempt(request, from, to, path)
    }

    /**
     * Two ends that face each other closely share the gap between them. A stub never reaches into another box: with no
     * room for a clear one it stops short, and its wire stays cut.
     */
    private fun stub(end: RouteEnd, other: RouteEnd): RouteStub {
        val gap = (other.x - end.x) * end.side.dx + (other.y - end.y) * end.side.dy
        val facing = end.side.dx == -other.side.dx && end.side.dy == -other.side.dy
        val full = if (facing && gap > 0.0 && gap < options.stub * 2) gap / 2 else options.stub
        val owner = obstacles.slot(end.owner)
        return Shrink.map { RouteStub(end, full * it) }
            .firstOrNull { obstacles.clear(end.x, end.y, it.tipX, it.tipY, owner) }
            ?: RouteStub(end, obstacles.free(end, full * Shrink.last(), owner), blocked = true)
    }

    private fun finish(attempts: List<Attempt>): List<EdgeRoute> {
        lanes.spread(attempts.mapNotNull { it.solved?.path })
        return attempts.map(Attempt::route)
    }

    private companion object {
        val Shrink = listOf(1.0, 0.5, 0.25)
    }

    private class Attempt(
        private val request: RouteRequest,
        private val from: RouteStub,
        private val to: RouteStub,
        val solved: SolvedRoute?,
    ) {
        fun route(): EdgeRoute =
            if (solved != null) EdgeRoute(request.id, solved.tier, solved.path.points())
            else EdgeRoute(
                request.id,
                RouteTier.Stub,
                listOf(from.end.x to from.end.y, from.tipX to from.tipY),
                listOf(to.tipX to to.tipY, to.end.x to to.end.y),
            )
    }
}
