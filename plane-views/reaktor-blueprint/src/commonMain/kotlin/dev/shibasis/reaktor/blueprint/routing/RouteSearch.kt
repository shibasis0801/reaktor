package dev.shibasis.reaktor.blueprint.routing

import kotlin.math.abs

/** A bounded A* over the lines the nearby boxes make. Used when no plain shape fits. */
internal class RouteSearch(
    private val obstacles: RouteObstacles,
    private val options: RouteOptions,
    private val bounds: RouteBox?,
) {
    fun solve(from: RouteStub, to: RouteStub): SolvedRoute? {
        val window = RouteWindow.between(from, to).grown(options.reach).within(bounds)
        val columns = lines(window, upright = true, from.tipX, to.tipX)
        val rows = lines(window, upright = false, from.tipY, to.tipY)
        if (columns.size.toLong() * rows.size > options.gridLimit) return null
        val corners = Walk(from, to, columns, rows).corners() ?: return null
        val path = RoutePath.of(from.end.x, from.end.y, *corners, to.end.x, to.end.y)
        return SolvedRoute(path, RouteTier.Search)
    }

    private fun lines(window: RouteWindow, upright: Boolean, start: Double, finish: Double): DoubleArray {
        val found = hashSetOf(start, finish)
        obstacles.lines(window, upright, found)
        return found.filter { window.spans(it, upright) || it == start || it == finish }.sorted().toDoubleArray()
    }

    /** One search. A state is a crossing of two lines and whether the wire reached it level or upright. */
    private inner class Walk(
        private val from: RouteStub,
        private val to: RouteStub,
        private val columns: DoubleArray,
        private val rows: DoubleArray,
    ) {
        private val states = columns.size * rows.size * 2
        private val costs = DoubleArray(states) { Double.POSITIVE_INFINITY }
        private val parents = IntArray(states) { -1 }
        private val frontier = RouteFrontier(256)
        private val goal = crossing(columns.at(to.tipX), rows.at(to.tipY))

        fun corners(): DoubleArray? {
            val start = crossing(columns.at(from.tipX), rows.at(from.tipY)) * 2 + if (from.end.side.dx == 0.0) 1 else 0
            costs[start] = 0.0
            frontier.push(start, 0.0)
            var spent = 0
            while (frontier.size > 0 && spent++ < options.searchLimit) {
                val state = frontier.pop()
                if (state / 2 == goal) return trace(state)
                spread(state, first = state == start)
            }
            return null
        }

        private fun spread(state: Int, first: Boolean) {
            val column = state / 2 % columns.size
            val row = state / 2 / columns.size
            for (turn in 0 until 4) {
                val nextColumn = column + StepX[turn]
                val nextRow = row + StepY[turn]
                if (nextColumn !in columns.indices || nextRow !in rows.indices) continue
                if (first && from.foldsTo(columns[nextColumn], rows[nextRow])) continue
                if (crossing(nextColumn, nextRow) == goal && to.foldsTo(columns[column], rows[row])) continue
                step(state, column, row, nextColumn, nextRow)
            }
        }

        private fun step(state: Int, column: Int, row: Int, nextColumn: Int, nextRow: Int) {
            val upright = if (column == nextColumn) 1 else 0
            val next = crossing(nextColumn, nextRow) * 2 + upright
            val away = abs(columns[column] - columns[nextColumn]) + abs(rows[row] - rows[nextRow])
            val cost = costs[state] + away + if (state % 2 == upright) 0.0 else options.bend
            if (cost >= costs[next]) return
            if (!obstacles.clear(columns[column], rows[row], columns[nextColumn], rows[nextRow])) return
            costs[next] = cost
            parents[next] = state
            frontier.push(next, cost + abs(columns[nextColumn] - to.tipX) + abs(rows[nextRow] - to.tipY))
        }

        private fun trace(last: Int): DoubleArray {
            val back = generateSequence(last) { state -> parents[state].takeIf { it >= 0 } }.toList().asReversed()
            return back.flatMap { state -> listOf(columnOf(state), rowOf(state)) }.toDoubleArray()
        }

        private fun columnOf(state: Int): Double = columns[state / 2 % columns.size]

        private fun rowOf(state: Int): Double = rows[state / 2 / columns.size]

        private fun crossing(column: Int, row: Int): Int = row * columns.size + column
    }

    private companion object {
        val StepX = intArrayOf(1, 0, -1, 0)
        val StepY = intArrayOf(0, 1, 0, -1)

        fun DoubleArray.at(value: Double): Int = indices.minByOrNull { abs(this[it] - value) } ?: 0
    }
}
