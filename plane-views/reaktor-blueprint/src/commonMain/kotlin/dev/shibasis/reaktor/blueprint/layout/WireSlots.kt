package dev.shibasis.reaktor.blueprint.layout

import kotlin.math.max

internal data class WireSlotPlan(
    val slots: IntArray,
    val overlapPairs: Long,
    val usedDenseFallback: Boolean,
)

internal object WireSlots {
    const val DENSE_OVERLAP_MULTIPLIER = 64L

    fun assign(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        crossings: (Int, Int) -> Int,
        key: (Int) -> Double,
        denseOverlapMultiplier: Long = DENSE_OVERLAP_MULTIPLIER,
    ): WireSlotPlan {
        val count = low.size
        if (count == 0) return WireSlotPlan(IntArray(0), 0L, usedDenseFallback = false)
        if (count == 1) return WireSlotPlan(IntArray(1), 0L, usedDenseFallback = false)
        val sweepOrder = sortedIntervalOrder(low, high)
        val overlapLimit = count.toLong() * denseOverlapMultiplier.coerceAtLeast(1L)
        val discovered = discoverOverlaps(low, high, clearance, sweepOrder, crossings, overlapLimit)
            ?: return WireSlotPlan(
                slots = partitionIntervals(low, high, clearance, sweepOrder),
                overlapPairs = overlapLimit + 1L,
                usedDenseFallback = true,
            )
        val sequence = orderSparseUnits(count, discovered.graph, key)
        val slots = assignTracksWithTree(low, high, clearance, sequence)
        return WireSlotPlan(slots, discovered.overlapPairs, usedDenseFallback = false)
    }

    fun countInRange(sorted: DoubleArray, lo: Double, hi: Double): Int {
        if (sorted.isEmpty() || lo > hi) return 0
        var left = 0
        var right = sorted.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (sorted[mid] < lo) left = mid + 1 else right = mid
        }
        val start = left
        right = sorted.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (sorted[mid] <= hi) left = mid + 1 else right = mid
        }
        return left - start
    }

    private fun sortedIntervalOrder(low: DoubleArray, high: DoubleArray): IntArray =
        IntArray(low.size) { it }
            .sortedWith(compareBy<Int>({ low[it] }, { high[it] }, { it }))
            .toIntArray()

    private fun discoverOverlaps(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        sweepOrder: IntArray,
        crossings: (Int, Int) -> Int,
        overlapLimit: Long,
    ): OverlapDiscovery? {
        val count = low.size
        val ends = DoubleArray(count) { high[it] + clearance }
        val endHeap = EndMinHeap(count, ends)
        val active = IntArray(count)
        val activePos = IntArray(count) { -1 }
        var activeCount = 0
        val edges = SparseEdgeBuffer(max(16, count * 2))
        val outgoing = IntArray(count)
        val incoming = IntArray(count)
        var overlapPairs = 0L

        for (u in sweepOrder) {
            val uLow = low[u]
            while (endHeap.isNotEmpty() && ends[endHeap.peek()] <= uLow) {
                val retired = endHeap.poll()
                val pos = activePos[retired]
                if (pos >= 0) {
                    val last = active[--activeCount]
                    active[pos] = last
                    activePos[last] = pos
                    activePos[retired] = -1
                }
            }
            val uEnd = ends[u]
            for (idx in 0 until activeCount) {
                val v = active[idx]
                if (uLow >= ends[v] || low[v] >= uEnd) continue
                overlapPairs++
                if (overlapPairs > overlapLimit) return null
                val gain = crossings(v, u) - crossings(u, v)
                recordPreference(u, v, gain, edges, outgoing, incoming)
            }
            activePos[u] = activeCount
            active[activeCount++] = u
            endHeap.push(u)
        }
        return OverlapDiscovery(SparsePreferenceGraph.from(count, edges, outgoing, incoming), overlapPairs)
    }

    private fun recordPreference(
        u: Int,
        v: Int,
        gain: Int,
        edges: SparseEdgeBuffer,
        outgoing: IntArray,
        incoming: IntArray,
    ) {
        if (gain > 0) {
            edges.add(u, v, gain)
            outgoing[u] += gain
            incoming[v] += gain
        } else if (gain < 0) {
            edges.add(v, u, -gain)
            outgoing[v] -= gain
            incoming[u] -= gain
        }
    }

    private fun partitionIntervals(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        sweepOrder: IntArray,
    ): IntArray {
        val count = low.size
        val slot = IntArray(count)
        val busy = TrackBusyHeap(count)
        val identityRanks = IntArray(count) { it }
        val freeTracks = RankHeap(count, identityRanks, maxOrder = false)
        var nextTrack = 0
        for (u in sweepOrder) {
            val uLow = low[u]
            while (busy.isNotEmpty() && busy.peekFreeAt() <= uLow) {
                freeTracks.push(busy.pollTrack())
            }
            val assigned = if (freeTracks.isNotEmpty()) freeTracks.poll() else nextTrack++
            slot[u] = assigned
            busy.push(assigned, high[u] + clearance)
        }
        return slot
    }

    private fun orderSparseUnits(
        count: Int,
        graph: SparsePreferenceGraph,
        key: (Int) -> Double,
    ): IntArray {
        val byKey = (0 until count).sortedWith(compareBy<Int> { key(it) }.thenBy { it })
        val rankOf = IntArray(count)
        byKey.forEachIndexed { pos, unit -> rankOf[unit] = pos }
        val state = OrderingState(count, graph, rankOf)
        return state.solve()
    }

    private fun assignTracksWithTree(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        sequence: IntArray,
    ): IntArray {
        val count = low.size
        val coords = uniqueSortedCoordinates(low, high, clearance)
        val tree = RangeMaxSegmentTree(max(1, coords.size * 2 - 1))
        val slot = IntArray(count)
        for (u in sequence) {
            val leftIdx = binarySearchCoordinate(coords, low[u])
            val rightIdx = binarySearchCoordinate(coords, high[u] + clearance)
            val ql = if (leftIdx < rightIdx) leftIdx * 2 + 1 else leftIdx * 2
            val qr = if (leftIdx < rightIdx) rightIdx * 2 - 1 else rightIdx * 2
            val assigned = tree.queryMax(ql, qr)
            slot[u] = assigned
            tree.updateMax(ql, qr, assigned + 1)
        }
        return slot
    }

    private fun uniqueSortedCoordinates(low: DoubleArray, high: DoubleArray, clearance: Double): DoubleArray {
        val count = low.size
        val raw = DoubleArray(count * 2)
        for (i in 0 until count) {
            raw[i * 2] = low[i]
            raw[i * 2 + 1] = high[i] + clearance
        }
        raw.sort()
        var unique = 0
        for (i in raw.indices) {
            if (unique == 0 || raw[i] != raw[unique - 1]) raw[unique++] = raw[i]
        }
        return raw.copyOf(unique)
    }

    private fun binarySearchCoordinate(coords: DoubleArray, target: Double): Int {
        var lo = 0
        var hi = coords.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val value = coords[mid]
            when {
                value < target -> lo = mid + 1
                value > target -> hi = mid - 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, coords.lastIndex)
    }
}

private data class OverlapDiscovery(
    val graph: SparsePreferenceGraph,
    val overlapPairs: Long,
)

private class SparseEdgeBuffer(initialCapacity: Int) {
    var from = IntArray(initialCapacity)
    var to = IntArray(initialCapacity)
    var weight = IntArray(initialCapacity)
    var size = 0

    fun add(u: Int, v: Int, w: Int) {
        if (size == from.size) {
            val next = from.size * 2
            from = from.copyOf(next)
            to = to.copyOf(next)
            weight = weight.copyOf(next)
        }
        from[size] = u
        to[size] = v
        weight[size] = w
        size++
    }
}

private class SparsePreferenceGraph(
    val outStart: IntArray,
    val outTo: IntArray,
    val outWeight: IntArray,
    val inStart: IntArray,
    val inFrom: IntArray,
    val inWeight: IntArray,
    val outgoing: IntArray,
    val incoming: IntArray,
) {
    companion object {
        fun from(
            count: Int,
            edges: SparseEdgeBuffer,
            outgoing: IntArray,
            incoming: IntArray,
        ): SparsePreferenceGraph {
            val outDeg = IntArray(count)
            val inDeg = IntArray(count)
            for (e in 0 until edges.size) {
                outDeg[edges.from[e]]++
                inDeg[edges.to[e]]++
            }
            val outStart = prefixSum(outDeg)
            val inStart = prefixSum(inDeg)
            val outTo = IntArray(edges.size)
            val outWeight = IntArray(edges.size)
            val inFrom = IntArray(edges.size)
            val inWeight = IntArray(edges.size)
            val outCursor = outStart.copyOf(count)
            val inCursor = inStart.copyOf(count)
            for (e in 0 until edges.size) {
                val u = edges.from[e]
                val v = edges.to[e]
                val w = edges.weight[e]
                val op = outCursor[u]++
                outTo[op] = v
                outWeight[op] = w
                val ip = inCursor[v]++
                inFrom[ip] = u
                inWeight[ip] = w
            }
            return SparsePreferenceGraph(outStart, outTo, outWeight, inStart, inFrom, inWeight, outgoing, incoming)
        }

        private fun prefixSum(degrees: IntArray): IntArray {
            val starts = IntArray(degrees.size + 1)
            for (i in degrees.indices) starts[i + 1] = starts[i] + degrees[i]
            return starts
        }
    }
}

private class OrderingState(
    private val count: Int,
    private val graph: SparsePreferenceGraph,
    rankOf: IntArray,
) {
    private val alive = BooleanArray(count) { true }
    private val outgoing = graph.outgoing
    private val incoming = graph.incoming
    private val sinks = RankHeap(count, rankOf, maxOrder = true)
    private val sources = RankHeap(count, rankOf, maxOrder = false)
    private val deltas = DeltaMaxHeap(count, rankOf)
    private val head = IntArray(count)
    private val tail = IntArray(count)
    private var headSize = 0
    private var tailSize = 0
    private var remaining = count

    init {
        for (u in 0 until count) {
            if (incoming[u] == 0) {
                sources.push(u)
            } else if (outgoing[u] == 0) {
                sinks.push(u)
            }
            deltas.push(u, outgoing[u] - incoming[u])
        }
    }

    fun solve(): IntArray {
        while (remaining > 0) {
            drainSettled()
            if (remaining > 0) breakCycle()
        }
        val result = IntArray(count)
        head.copyInto(result, 0, 0, headSize)
        for (i in 0 until tailSize) {
            result[headSize + i] = tail[tailSize - 1 - i]
        }
        return result
    }

    private fun drainSettled() {
        var settled = true
        while (settled) {
            settled = false
            while (sinks.isNotEmpty()) {
                val u = sinks.poll()
                if (!alive[u] || outgoing[u] != 0 || incoming[u] <= 0) continue
                tail[tailSize++] = u
                remove(u)
                settled = true
            }
            while (sources.isNotEmpty()) {
                val u = sources.poll()
                if (!alive[u] || incoming[u] != 0) continue
                head[headSize++] = u
                remove(u)
                settled = true
            }
        }
    }

    private fun breakCycle() {
        while (deltas.isNotEmpty()) {
            val u = deltas.peekUnit()
            val expected = deltas.peekDelta()
            deltas.pop()
            if (!alive[u] || outgoing[u] - incoming[u] != expected) continue
            head[headSize++] = u
            remove(u)
            return
        }
    }

    private fun remove(u: Int) {
        alive[u] = false
        remaining--
        for (idx in graph.outStart[u] until graph.outStart[u + 1]) {
            val v = graph.outTo[idx]
            if (!alive[v]) continue
            incoming[v] -= graph.outWeight[idx]
            enqueueIfSettled(v)
        }
        for (idx in graph.inStart[u] until graph.inStart[u + 1]) {
            val v = graph.inFrom[idx]
            if (!alive[v]) continue
            outgoing[v] -= graph.inWeight[idx]
            enqueueIfSettled(v)
        }
    }

    private fun enqueueIfSettled(v: Int) {
        if (incoming[v] == 0) {
            sources.push(v)
        } else if (outgoing[v] == 0) {
            sinks.push(v)
        }
        deltas.push(v, outgoing[v] - incoming[v])
    }
}
