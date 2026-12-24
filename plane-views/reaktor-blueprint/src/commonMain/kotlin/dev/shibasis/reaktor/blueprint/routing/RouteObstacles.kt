package dev.shibasis.reaktor.blueprint.routing

import dev.shibasis.reaktor.blueprint.product.SpatialGrid
import kotlin.math.max
import kotlin.math.min

/** Every box a wire avoids, grown by the clearance. A wire may run along a grown side, never inside it. */
internal class RouteObstacles(boxes: List<RouteBox>, private val clearance: Double) {
    private val sides = FloatArray(boxes.size * SidesPerBox)
    private val slots = HashMap<String, Int>(boxes.size)
    private val grid = SpatialGrid(CellSize)

    init {
        boxes.forEachIndexed { slot, box ->
            slots[box.id] = slot
            sides[slot * SidesPerBox] = (box.left - clearance).toFloat()
            sides[slot * SidesPerBox + 1] = (box.top - clearance).toFloat()
            sides[slot * SidesPerBox + 2] = (box.right + clearance).toFloat()
            sides[slot * SidesPerBox + 3] = (box.bottom + clearance).toFloat()
        }
        grid.rebuild(sides)
    }

    fun slot(id: String?): Int = slots[id] ?: NoBox

    /** Whether a level or upright leg stays out of every box but [except] and [also]. */
    fun clear(x0: Double, y0: Double, x1: Double, y1: Double, except: Int = NoBox, also: Int = NoBox): Boolean {
        var open = true
        visit(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1)) { slot ->
            if (slot != except && slot != also) open = false
        }
        return open
    }

    /** How much of [length] can be drawn from an end before it would touch a box itself, clearance aside. */
    fun free(end: RouteEnd, length: Double, except: Int): Double {
        val x = end.x + end.side.dx * length
        val y = end.y + end.side.dy * length
        var open = length
        visit(min(end.x, x), min(end.y, y), max(end.x, x), max(end.y, y)) { slot ->
            if (slot != except) open = min(open, ahead(slot * SidesPerBox, end))
        }
        return max(0.0, open)
    }

    /** Distance from an end to the near side of a box in its way. A box beside the end is no hindrance. */
    private fun ahead(base: Int, end: RouteEnd): Double {
        val left = sides[base] + clearance
        val top = sides[base + 1] + clearance
        val right = sides[base + 2] - clearance
        val bottom = sides[base + 3] - clearance
        val beside = if (end.side.dx != 0.0) end.y <= top || end.y >= bottom else end.x <= left || end.x >= right
        return when {
            beside -> Double.POSITIVE_INFINITY
            end.side.dx > 0.0 -> left - end.x
            end.side.dx < 0.0 -> end.x - right
            end.side.dy > 0.0 -> top - end.y
            else -> end.y - bottom
        }
    }

    /** Adds the grown left and right sides near the window to [into], or top and bottom ones. */
    fun lines(window: RouteWindow, upright: Boolean, into: MutableCollection<Double>) {
        val first = if (upright) 0 else 1
        visit(window.left, window.top, window.right, window.bottom) { slot ->
            into += sides[slot * SidesPerBox + first].toDouble()
            into += sides[slot * SidesPerBox + first + 2].toDouble()
        }
    }

    /** How far an upright leg at [at], or a level one, can slide each way before it meets a box. */
    fun band(upright: Boolean, at: Double, low: Double, high: Double, reach: Double): RouteBand {
        var from = at - reach
        var to = at + reach
        val side = if (upright) 0 else 1
        val window = if (upright) RouteWindow(from, low, to, high) else RouteWindow(low, from, high, to)
        visit(window.left, window.top, window.right, window.bottom) { slot ->
            val near = sides[slot * SidesPerBox + side].toDouble()
            val far = sides[slot * SidesPerBox + side + 2].toDouble()
            if (far <= at + Skin) from = max(from, far) else if (near >= at - Skin) to = min(to, near)
        }
        return RouteBand(min(from, at), max(to, at))
    }

    private inline fun visit(left: Double, top: Double, right: Double, bottom: Double, crossinline hit: (Int) -> Unit) {
        grid.queryRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), sides) { slot ->
            if (enters(slot * SidesPerBox, left, top, right, bottom)) hit(slot)
        }
    }

    private fun enters(base: Int, left: Double, top: Double, right: Double, bottom: Double): Boolean =
        sides[base] + Skin < right && sides[base + 2] - Skin > left &&
            sides[base + 1] + Skin < bottom && sides[base + 3] - Skin > top

    companion object {
        const val NoBox = -1
        const val Skin = 0.01
        private const val SidesPerBox = 4
        private const val CellSize = 256f
    }
}

/** A search area in world units. */
internal class RouteWindow(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    fun grown(by: Double) = RouteWindow(left - by, top - by, right + by, bottom + by)

    fun within(bounds: RouteBox?): RouteWindow = if (bounds == null) this else RouteWindow(
        max(left, bounds.left),
        max(top, bounds.top),
        min(right, bounds.right),
        min(bottom, bounds.bottom),
    )

    fun spans(line: Double, upright: Boolean): Boolean = if (upright) line in left..right else line in top..bottom

    companion object {
        fun between(from: RouteStub, to: RouteStub) = RouteWindow(
            min(from.tipX, to.tipX),
            min(from.tipY, to.tipY),
            max(from.tipX, to.tipX),
            max(from.tipY, to.tipY),
        )
    }
}

/** The range one leg may slide in. */
internal class RouteBand(val from: Double, val to: Double) {
    val width: Double get() = to - from
}
