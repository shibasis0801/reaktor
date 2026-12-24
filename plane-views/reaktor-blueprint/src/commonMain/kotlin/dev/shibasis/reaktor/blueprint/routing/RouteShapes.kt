package dev.shibasis.reaktor.blueprint.routing

import kotlin.math.abs

/** An end with its stub: the wire leaves [end] square to its box and is free to turn at the tip. */
internal class RouteStub(val end: RouteEnd, length: Double, val blocked: Boolean = false) {
    val tipX = end.x + end.side.dx * length
    val tipY = end.y + end.side.dy * length

    /** Whether a leg from the tip to a point turns back over the stub. */
    fun foldsTo(x: Double, y: Double): Boolean =
        (x - tipX) * end.side.dx + (y - tipY) * end.side.dy < -RouteObstacles.Skin
}

/** A clear path and the shape it took. */
internal class SolvedRoute(val path: RoutePath, val tier: RouteTier)

/** Tries the shapes a wire usually needs: a straight line first, then one turn lane between the two stubs. */
internal class RouteShapes(
    private val obstacles: RouteObstacles,
    private val options: RouteOptions,
    private val bounds: RouteBox?,
) {
    fun solve(from: RouteStub, to: RouteStub): SolvedRoute? =
        direct(from.end, to.end) ?: best(turned(from, to, upright = true), turned(from, to, upright = false))

    private fun direct(from: RouteEnd, to: RouteEnd): SolvedRoute? {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val facing = from.side.dx == -to.side.dx && from.side.dy == -to.side.dy
        val ahead = dx * from.side.dx + dy * from.side.dy > 0.0
        val offLine = abs(dx * from.side.dy) + abs(dy * from.side.dx)
        if (!facing || !ahead || offLine > RouteObstacles.Skin) return null
        val open = obstacles.clear(from.x, from.y, to.x, to.y, obstacles.slot(from.owner), obstacles.slot(to.owner))
        return if (open) SolvedRoute(RoutePath.of(from.x, from.y, to.x, to.y), RouteTier.Direct) else null
    }

    /** One upright lane between the two tips, or one level lane. */
    private fun turned(from: RouteStub, to: RouteStub, upright: Boolean): SolvedRoute? {
        val start = if (upright) from.tipX else from.tipY
        val finish = if (upright) to.tipX else to.tipY
        return lanes(from, to, upright)
            .sortedWith(compareBy({ abs(it - start) + abs(it - finish) }, { abs(it - finish) }, { it }))
            .firstNotNullOfOrNull { lane ->
                if (upright) shape(from, to, lane, from.tipY, lane, to.tipY)
                else shape(from, to, from.tipX, lane, to.tipX, lane)
            }
    }

    private fun lanes(from: RouteStub, to: RouteStub, upright: Boolean): List<Double> {
        val window = RouteWindow.between(from, to).grown(options.reach).within(bounds)
        val start = if (upright) from.tipX else from.tipY
        val finish = if (upright) to.tipX else to.tipY
        val found = hashSetOf(start, finish, (start + finish) / 2)
        obstacles.lines(window, upright, found)
        return found.filter { window.spans(it, upright) }
    }

    private fun shape(from: RouteStub, to: RouteStub, ax: Double, ay: Double, bx: Double, by: Double): SolvedRoute? {
        if (from.foldsTo(ax, ay) || to.foldsTo(bx, by)) return null
        val open = obstacles.clear(from.tipX, from.tipY, ax, ay) &&
            obstacles.clear(ax, ay, bx, by) &&
            obstacles.clear(bx, by, to.tipX, to.tipY)
        if (!open) return null
        val path = RoutePath.of(
            from.end.x, from.end.y, from.tipX, from.tipY, ax, ay, bx, by, to.tipX, to.tipY, to.end.x, to.end.y,
        )
        return SolvedRoute(path, if (path.legs <= 3) RouteTier.ThreeSegment else RouteTier.FiveSegment)
    }

    private fun best(first: SolvedRoute?, second: SolvedRoute?): SolvedRoute? =
        listOfNotNull(first, second).minByOrNull { it.path.length() + it.path.legs * options.bend }
}
