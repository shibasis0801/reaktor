package dev.shibasis.reaktor.blueprint.layout

import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

class WireSlotsTest {
    @Test
    fun sparseSweepMatchesReferenceAcrossRandomizedGapsAndCycles() {
        val random = Random(42)
        val clearance = 24.0
        for (trial in 0 until 25) {
            val count = 18 + trial % 12
            val enter = DoubleArray(count) { random.nextInt(0, 600).toDouble() }
            val leave = DoubleArray(count) { random.nextInt(0, 600).toDouble() }
            val low = DoubleArray(count) { min(enter[it], leave[it]) }
            val high = DoubleArray(count) { max(enter[it], leave[it]) }
            val key: (Int) -> Double = { u -> if (leave[u] > enter[u]) -1e7 - enter[u] else enter[u] }
            val crossings: (Int, Int) -> Int = { west, east ->
                val a = if (enter[east] >= low[west] - 0.5 && enter[east] <= high[west] + 0.5) 1 else 0
                val b = if (leave[west] >= low[east] - 0.5 && leave[west] <= high[east] + 0.5) 1 else 0
                a + b
            }
            val expected = referenceDenseSlots(low, high, clearance, crossings, key)
            val actualPlan = WireSlots.assign(low, high, clearance, crossings, key)

            assertFalse(actualPlan.usedDenseFallback)
            assertNoClearanceViolations(low, high, clearance, actualPlan.slots)
            val expectedCrossings = totalCrossings(low, high, clearance, expected, crossings)
            val actualCrossings = totalCrossings(low, high, clearance, actualPlan.slots, crossings)
            assertTrue(
                actualCrossings <= expectedCrossings,
                "Trial $trial crossing regression: actual=$actualCrossings expected=$expectedCrossings",
            )
            assertContentEquals(actualPlan.slots, WireSlots.assign(low, high, clearance, crossings, key).slots)
        }
    }

    @Test
    fun sparseAndDenseFallbackHandle4516RoutingUnitsWithoutQuadraticMemoryBlowup() {
        val count = 4_516
        val clearance = 24.0
        val sparseLow = DoubleArray(count) { it * 10.0 }
        val sparseHigh = DoubleArray(count) { it * 10.0 + 45.0 }
        val crossings: (Int, Int) -> Int = { west, east -> if (west < east) 1 else 0 }
        val key: (Int) -> Double = { it.toDouble() }

        val (sparsePlan, sparseDuration) = measureTimedValue {
            WireSlots.assign(sparseLow, sparseHigh, clearance, crossings, key)
        }
        assertFalse(sparsePlan.usedDenseFallback)
        assertEquals(count, sparsePlan.slots.size)
        assertNoClearanceViolations(sparseLow, sparseHigh, clearance, sparsePlan.slots)
        assertTrue(sparseDuration.inWholeMilliseconds < 2_000L, "Sparse 4516-unit sweep took $sparseDuration")

        val denseLow = DoubleArray(count) { (it % 16) * 2.0 }
        val denseHigh = DoubleArray(count) { 5_000.0 + (it % 16) * 2.0 }
        val (densePlan, denseDuration) = measureTimedValue {
            WireSlots.assign(denseLow, denseHigh, clearance, crossings, key)
        }
        assertTrue(densePlan.usedDenseFallback)
        assertEquals(count, densePlan.slots.size)
        assertNoClearanceViolations(denseLow, denseHigh, clearance, densePlan.slots)
        assertContentEquals(densePlan.slots, WireSlots.assign(denseLow, denseHigh, clearance, crossings, key).slots)
        assertTrue(denseDuration.inWholeMilliseconds < 2_000L, "Dense 4516-unit fallback took $denseDuration")
    }

    @Test
    fun layeredLayoutPreservesEndpointsAndDeterminismWithSparseSlots() {
        val nodes = (0 until 40).map { index ->
            LayeredNode("n$index", width = 140.0, height = 44.0)
        }
        val edges = buildList {
            for (i in 0 until 20) {
                add(LayeredEdge("e-$i-a", "n$i", "n${20 + (i * 7) % 20}"))
                add(LayeredEdge("e-$i-b", "n$i", "n${20 + (i * 11 + 3) % 20}"))
            }
        }
        val first = Layered.layout(nodes, edges, LayeredSpacing())
        val second = Layered.layout(nodes, edges, LayeredSpacing())
        assertEquals(edges.size, first.routes.size)
        assertEquals(first.width, second.width)
        assertEquals(first.height, second.height)
        for (i in edges.indices) {
            val routeA = first.routes[i]
            val routeB = second.routes[i]
            assertContentEquals(routeA, routeB)
            assertTrue(routeA.size >= 4)
        }
    }

    @Test
    fun highDegreeFanUsesLogarithmicRangeCountAndObstacleIndexMatchesExactScan() {
        val fanSize = 2_000
        val sortedTargets = DoubleArray(fanSize) { it * 10.0 }
        assertEquals(fanSize, WireSlots.countInRange(sortedTargets, -1.0, fanSize * 10.0))
        assertEquals(11, WireSlots.countInRange(sortedTargets, 100.0, 200.0))
        assertEquals(0, WireSlots.countInRange(sortedTargets, 101.0, 109.0))

        val low = DoubleArray(fanSize + 1) { i -> if (i == 0) 0.0 else (i - 1) * 40.0 }
        val high = DoubleArray(fanSize + 1) { i -> if (i == 0) fanSize * 40.0 else (i - 1) * 40.0 + 10.0 }
        var comparisons = 0L
        val (plan, elapsed) = measureTimedValue {
            WireSlots.assign(
                low = low,
                high = high,
                clearance = 24.0,
                crossings = { west, east ->
                    comparisons++
                    WireSlots.countInRange(sortedTargets, low[west], high[west]) +
                        WireSlots.countInRange(sortedTargets, low[east], high[east])
                },
                key = { it.toDouble() },
            )
        }
        assertFalse(plan.usedDenseFallback)
        assertNoClearanceViolations(low, high, 24.0, plan.slots)
        assertTrue(comparisons <= fanSize * 4L, "Expected O(N) pair evaluations, got $comparisons")
        assertTrue(elapsed.inWholeMilliseconds < 1_000L, "High-degree fan sweep took $elapsed")

        val random = Random(7)
        val n = 300
        val lefts = DoubleArray(n) { random.nextDouble(0.0, 4_000.0) }
        val rights = DoubleArray(n) { lefts[it] + random.nextDouble(20.0, 200.0) }
        val tops = DoubleArray(n) { random.nextDouble(0.0, 2_000.0) }
        val bottoms = DoubleArray(n) { tops[it] + random.nextDouble(20.0, 120.0) }
        val index = CorridorObstacleIndex(lefts, rights, tops, bottoms)
        for (q in 0 until 100) {
            val a = random.nextDouble(0.0, 4_000.0)
            val b = a + random.nextDouble(10.0, 1_500.0)
            val actual = index.minTopAndMaxBottom(a, b, fallbackMin = 500.0, fallbackMax = 600.0)
            val blocking = (0 until n).filter { lefts[it] < b && rights[it] > a }
            val expectedMin = blocking.minOfOrNull { tops[it] } ?: 500.0
            val expectedMax = blocking.maxOfOrNull { bottoms[it] } ?: 600.0
            assertEquals(expectedMin to expectedMax, actual)
        }
    }

    private fun assertNoClearanceViolations(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        slots: IntArray,
    ) {
        val byTrack = HashMap<Int, MutableList<Int>>()
        for (u in slots.indices) {
            assertTrue(slots[u] >= 0)
            byTrack.getOrPut(slots[u]) { ArrayList() }.add(u)
        }
        for ((track, members) in byTrack) {
            members.sortWith(compareBy<Int>({ low[it] }, { high[it] }, { it }))
            for (i in 1 until members.size) {
                val prev = members[i - 1]
                val curr = members[i]
                assertTrue(
                    high[prev] + clearance <= low[curr],
                    "Clearance violation on track $track between $prev and $curr",
                )
            }
        }
    }

    private fun totalCrossings(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        slots: IntArray,
        crossings: (Int, Int) -> Int,
    ): Int {
        var total = 0
        for (u in slots.indices) {
            for (v in u + 1 until slots.size) {
                if (low[u] >= high[v] + clearance || low[v] >= high[u] + clearance) continue
                total += if (slots[u] < slots[v]) crossings(u, v) else crossings(v, u)
            }
        }
        return total
    }

    private fun referenceDenseSlots(
        low: DoubleArray,
        high: DoubleArray,
        clearance: Double,
        crossings: (Int, Int) -> Int,
        key: (Int) -> Double,
    ): IntArray {
        val count = low.size
        fun overlaps(u: Int, v: Int) = low[u] < high[v] + clearance && low[v] < high[u] + clearance
        val prefer = Array(count) { IntArray(count) }
        val outgoing = IntArray(count)
        val incoming = IntArray(count)
        for (u in 0 until count) {
            for (v in u + 1 until count) {
                if (!overlaps(u, v)) continue
                val gain = crossings(v, u) - crossings(u, v)
                if (gain > 0) {
                    prefer[u][v] = gain
                    outgoing[u] += gain
                    incoming[v] += gain
                } else if (gain < 0) {
                    prefer[v][u] = -gain
                    outgoing[v] -= gain
                    incoming[u] -= gain
                }
            }
        }
        val order = referenceOrder(count, prefer, outgoing, incoming, key)
        val slot = IntArray(count)
        val done = ArrayList<Int>(count)
        for (u in order) {
            slot[u] = done.filter { overlaps(u, it) }.maxOfOrNull { slot[it] + 1 } ?: 0
            done += u
        }
        return slot
    }

    private fun referenceOrder(
        count: Int,
        prefer: Array<IntArray>,
        outgoing: IntArray,
        incoming: IntArray,
        key: (Int) -> Double,
    ): List<Int> {
        val byKey = (0 until count).sortedWith(compareBy<Int> { key(it) }.thenBy { it })
        val alive = BooleanArray(count) { true }
        val head = ArrayList<Int>(count)
        val tail = ArrayList<Int>(count)
        fun remove(u: Int) {
            alive[u] = false
            for (v in 0 until count) {
                if (!alive[v]) continue
                outgoing[v] -= prefer[v][u]
                incoming[v] -= prefer[u][v]
            }
        }
        var left = count
        while (left > 0) {
            var settled = true
            while (settled) {
                settled = false
                byKey.asReversed().forEach { u ->
                    if (alive[u] && outgoing[u] == 0 && incoming[u] > 0) {
                        tail += u
                        remove(u)
                        left--
                        settled = true
                    }
                }
                byKey.forEach { u ->
                    if (alive[u] && incoming[u] == 0) {
                        head += u
                        remove(u)
                        left--
                        settled = true
                    }
                }
            }
            if (left > 0) {
                byKey.filter { alive[it] }.maxByOrNull { outgoing[it] - incoming[it] }?.let { u ->
                    head += u
                    remove(u)
                    left--
                }
            }
        }
        return head + tail.asReversed()
    }
}
