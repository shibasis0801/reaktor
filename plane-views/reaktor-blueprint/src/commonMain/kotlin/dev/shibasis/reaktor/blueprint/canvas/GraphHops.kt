package dev.shibasis.reaktor.blueprint.canvas

import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Link
import kotlin.math.min

internal class GraphHops private constructor(val order: List<String>) {
    private val place = HashMap<String, Int>(order.size * 2).also { map ->
        order.forEachIndexed { index, id -> map[id] = index }
    }

    val size: Int get() = order.size

    operator fun contains(id: String): Boolean = id in place

    fun downstream(from: String?): String? {
        if (order.isEmpty()) return null
        val at = from?.let(place::get) ?: return order.first()
        return order[(at + 1) % order.size]
    }

    fun upstream(from: String?): String? {
        if (order.isEmpty()) return null
        val at = from?.let(place::get) ?: return order.last()
        return order[(at - 1 + order.size) % order.size]
    }

    companion object {
        val Empty = GraphHops(emptyList())

        fun of(cards: Collection<Card>, links: List<Link>): GraphHops {
            if (cards.isEmpty()) return Empty
            val reading = cards.sortedWith(compareBy<Card>({ it.y }, { it.x }, { it.id })).map { it.id }
            val rank = HashMap<String, Int>(reading.size * 2).also { map ->
                reading.forEachIndexed { index, id -> map[id] = index }
            }
            val next = successors(reading.size, links, rank)
            return GraphHops(walk(reading, next, StrongUnits(next).unit))
        }

        private fun successors(count: Int, links: List<Link>, rank: Map<String, Int>): Array<IntArray> {
            val sets = Array(count) { LinkedHashSet<Int>() }
            for (link in links) {
                val from = rank[if (link.reversed) link.to else link.from] ?: continue
                val to = rank[if (link.reversed) link.from else link.to] ?: continue
                if (from != to) sets[from] += to
            }
            return Array(count) { sets[it].toIntArray().apply { sort() } }
        }

        private fun walk(reading: List<String>, next: Array<IntArray>, unit: IntArray): List<String> {
            val units = (unit.maxOrNull() ?: -1) + 1
            val members = Array(units) { ArrayList<Int>() }
            unit.forEachIndexed { card, owner -> members[owner] += card }
            val after = Array(units) { HashSet<Int>() }
            val waiting = IntArray(units)
            for (card in next.indices) {
                for (target in next[card]) {
                    if (unit[card] != unit[target] && after[unit[card]].add(unit[target])) waiting[unit[target]]++
                }
            }
            val first = IntArray(units) { members[it].first() }
            val byReading = compareByDescending<Int> { first[it] }
            val stack = ArrayDeque<Int>()
            (0 until units).filter { waiting[it] == 0 }.sortedWith(byReading).forEach(stack::addLast)
            val order = ArrayList<String>(reading.size)
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                members[current].forEach { order += reading[it] }
                val ready = after[current].filter { target ->
                    waiting[target]--
                    waiting[target] == 0
                }
                ready.sortedWith(byReading).forEach(stack::addLast)
            }
            return order
        }
    }
}

private class StrongUnits(private val next: Array<IntArray>) {
    private val index = IntArray(next.size) { -1 }
    private val low = IntArray(next.size)
    private val held = BooleanArray(next.size)
    private val stack = IntArray(next.size)
    private val frames = IntArray(next.size)
    private val edges = IntArray(next.size)
    private var top = 0
    private var depth = 0
    private var counter = 0
    private var units = 0
    val unit = IntArray(next.size) { -1 }

    init {
        for (root in next.indices) if (index[root] < 0) visit(root)
    }

    private fun visit(root: Int) {
        enter(root)
        while (depth > 0) {
            val card = frames[depth - 1]
            val targets = next[card]
            if (edges[depth - 1] < targets.size) {
                val target = targets[edges[depth - 1]++]
                when {
                    index[target] < 0 -> enter(target)
                    held[target] -> low[card] = min(low[card], index[target])
                }
                continue
            }
            if (low[card] == index[card]) close(card)
            depth--
            if (depth > 0) low[frames[depth - 1]] = min(low[frames[depth - 1]], low[card])
        }
    }

    private fun enter(card: Int) {
        index[card] = counter
        low[card] = counter
        counter++
        stack[top++] = card
        held[card] = true
        frames[depth] = card
        edges[depth] = 0
        depth++
    }

    private fun close(card: Int) {
        do {
            val member = stack[--top]
            held[member] = false
            unit[member] = units
        } while (member != card)
        units++
    }
}
