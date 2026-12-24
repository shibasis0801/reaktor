package dev.shibasis.reaktor.portgraph.graph

private const val UNVISITED = -1

/** The depth-first walk behind [Topology.teardown], iterative so deep chains never exhaust a stack. */
internal class TeardownWalk(private val topology: Topology) {
    private val size = topology.size
    private val order = IntArray(size)
    private val cursor = IntArray(size) { UNVISITED }
    private val stack = IntArray(size)
    private var depth = 0
    private var finished = 0

    fun run(): IntArray {
        for (root in 0 until size) {
            if (cursor[root] == UNVISITED) descend(root)
        }
        return order
    }

    private fun enter(member: Int) {
        cursor[member] = topology.offsets[member]
        stack[depth++] = member
    }

    private fun descend(root: Int) {
        enter(root)
        while (depth > 0) {
            val member = stack[depth - 1]
            if (cursor[member] == topology.offsets[member + 1]) {
                depth--
                order[size - 1 - finished++] = member
                continue
            }
            val provider = topology.providers[cursor[member]++]
            if (cursor[provider] == UNVISITED) enter(provider)
        }
    }
}

/** Tarjan's strongly connected components, iterative, marking every member of a cyclic one. */
internal class CycleComponents(private val topology: Topology) {
    private val size = topology.size
    private val cyclic = BooleanArray(size)
    private val found = IntArray(size) { UNVISITED }
    private val low = IntArray(size)
    private val cursor = IntArray(size)
    private val held = IntArray(size)
    private val holding = BooleanArray(size)
    private val calls = IntArray(size)
    private var seen = 0
    private var top = 0
    private var depth = 0

    fun run(): BooleanArray {
        for (root in 0 until size) {
            if (found[root] == UNVISITED) descend(root)
        }
        return cyclic
    }

    private fun enter(member: Int) {
        found[member] = seen
        low[member] = seen++
        cursor[member] = topology.offsets[member]
        held[top++] = member
        holding[member] = true
        calls[depth++] = member
    }

    private fun descend(root: Int) {
        enter(root)
        while (depth > 0) {
            val member = calls[depth - 1]
            if (cursor[member] == topology.offsets[member + 1]) {
                finish(member)
                continue
            }
            val provider = topology.providers[cursor[member]++]
            when {
                found[provider] == UNVISITED -> enter(provider)
                holding[provider] -> low[member] = minOf(low[member], found[provider])
            }
        }
    }

    private fun finish(member: Int) {
        depth--
        if (depth > 0) {
            val parent = calls[depth - 1]
            low[parent] = minOf(low[parent], low[member])
        }
        if (low[member] == found[member]) settle(member)
    }

    private fun settle(root: Int) {
        var start = top - 1
        while (held[start] != root) start--
        val shared = top - start > 1
        for (at in start until top) {
            val member = held[at]
            holding[member] = false
            cyclic[member] = shared || member in topology.providersOf(member)
        }
        top = start
    }
}
