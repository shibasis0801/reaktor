package dev.shibasis.reaktor.blueprint.routing

/** A binary heap of cells by cost. Equal costs leave in the order they came, so a search repeats exactly. */
internal class RouteFrontier(capacity: Int) {
    private var cells = IntArray(capacity)
    private var costs = DoubleArray(capacity)
    private var turns = IntArray(capacity)
    private var pushed = 0
    var size: Int = 0
        private set

    fun push(cell: Int, cost: Double) {
        if (size == cells.size) grow()
        var at = size++
        val turn = pushed++
        while (at > 0) {
            val parent = (at - 1) ushr 1
            if (!before(cost, turn, parent)) break
            move(parent, at)
            at = parent
        }
        put(at, cell, cost, turn)
    }

    fun pop(): Int {
        val top = cells[0]
        size--
        if (size > 0) sink(cells[size], costs[size], turns[size])
        return top
    }

    private fun sink(cell: Int, cost: Double, turn: Int) {
        var at = 0
        while (true) {
            var child = at * 2 + 1
            if (child >= size) break
            if (child + 1 < size && before(costs[child + 1], turns[child + 1], child)) child++
            if (before(cost, turn, child)) break
            move(child, at)
            at = child
        }
        put(at, cell, cost, turn)
    }

    private fun before(cost: Double, turn: Int, other: Int): Boolean =
        cost < costs[other] || cost == costs[other] && turn < turns[other]

    private fun move(from: Int, to: Int) = put(to, cells[from], costs[from], turns[from])

    private fun put(at: Int, cell: Int, cost: Double, turn: Int) {
        cells[at] = cell
        costs[at] = cost
        turns[at] = turn
    }

    private fun grow() {
        val room = maxOf(cells.size * 2, 64)
        cells = cells.copyOf(room)
        costs = costs.copyOf(room)
        turns = turns.copyOf(room)
    }
}
