package dev.shibasis.reaktor.blueprint.layout

import kotlin.math.max
import kotlin.math.min

internal class EndMinHeap(capacity: Int, private val ends: DoubleArray) {
    private val items = IntArray(max(4, capacity))
    var size: Int = 0
        private set

    fun isNotEmpty(): Boolean = size > 0

    fun peek(): Int = items[0]

    fun push(unit: Int) {
        var index = size++
        items[index] = unit
        while (index > 0) {
            val parent = (index - 1) ushr 1
            if (!comesBefore(items[index], items[parent])) break
            swap(index, parent)
            index = parent
        }
    }

    fun poll(): Int {
        val top = items[0]
        size--
        if (size > 0) {
            items[0] = items[size]
            siftDown(0)
        }
        return top
    }

    private fun siftDown(start: Int) {
        var index = start
        while (true) {
            val left = (index shl 1) + 1
            if (left >= size) break
            val right = left + 1
            val best = if (right < size && comesBefore(items[right], items[left])) right else left
            if (!comesBefore(items[best], items[index])) break
            swap(index, best)
            index = best
        }
    }

    private fun comesBefore(first: Int, second: Int): Boolean {
        val a = ends[first]
        val b = ends[second]
        return a < b || (a == b && first < second)
    }

    private fun swap(a: Int, b: Int) {
        val tmp = items[a]
        items[a] = items[b]
        items[b] = tmp
    }
}

internal class RankHeap(capacity: Int, private val rankOf: IntArray, private val maxOrder: Boolean) {
    private var items = IntArray(max(4, capacity))
    var size: Int = 0
        private set

    fun isNotEmpty(): Boolean = size > 0

    fun push(unit: Int) {
        if (size == items.size) items = items.copyOf(items.size * 2)
        var index = size++
        items[index] = unit
        while (index > 0) {
            val parent = (index - 1) ushr 1
            if (!comesBefore(items[index], items[parent])) break
            swap(index, parent)
            index = parent
        }
    }

    fun poll(): Int {
        val top = items[0]
        size--
        if (size > 0) {
            items[0] = items[size]
            siftDown(0)
        }
        return top
    }

    private fun siftDown(start: Int) {
        var index = start
        while (true) {
            val left = (index shl 1) + 1
            if (left >= size) break
            val right = left + 1
            val best = if (right < size && comesBefore(items[right], items[left])) right else left
            if (!comesBefore(items[best], items[index])) break
            swap(index, best)
            index = best
        }
    }

    private fun comesBefore(first: Int, second: Int): Boolean =
        if (maxOrder) rankOf[first] > rankOf[second] else rankOf[first] < rankOf[second]

    private fun swap(a: Int, b: Int) {
        val tmp = items[a]
        items[a] = items[b]
        items[b] = tmp
    }
}

internal class DeltaMaxHeap(capacity: Int, private val rankOf: IntArray) {
    private var units = IntArray(max(4, capacity))
    private var deltas = IntArray(max(4, capacity))
    var size: Int = 0
        private set

    fun isNotEmpty(): Boolean = size > 0

    fun push(unit: Int, delta: Int) {
        if (size == units.size) {
            val next = units.size * 2
            units = units.copyOf(next)
            deltas = deltas.copyOf(next)
        }
        var index = size++
        units[index] = unit
        deltas[index] = delta
        while (index > 0) {
            val parent = (index - 1) ushr 1
            if (!comesBefore(index, parent)) break
            swap(index, parent)
            index = parent
        }
    }

    fun peekUnit(): Int = units[0]

    fun peekDelta(): Int = deltas[0]

    fun pop() {
        size--
        if (size > 0) {
            units[0] = units[size]
            deltas[0] = deltas[size]
            siftDown(0)
        }
    }

    private fun siftDown(start: Int) {
        var index = start
        while (true) {
            val left = (index shl 1) + 1
            if (left >= size) break
            val right = left + 1
            val best = if (right < size && comesBefore(right, left)) right else left
            if (!comesBefore(best, index)) break
            swap(index, best)
            index = best
        }
    }

    private fun comesBefore(a: Int, b: Int): Boolean {
        val da = deltas[a]
        val db = deltas[b]
        return da > db || (da == db && rankOf[units[a]] < rankOf[units[b]])
    }

    private fun swap(a: Int, b: Int) {
        val tu = units[a]
        units[a] = units[b]
        units[b] = tu
        val td = deltas[a]
        deltas[a] = deltas[b]
        deltas[b] = td
    }
}

internal class TrackBusyHeap(capacity: Int) {
    private var tracks = IntArray(max(4, capacity))
    private var freeAt = DoubleArray(max(4, capacity))
    var size: Int = 0
        private set

    fun isNotEmpty(): Boolean = size > 0

    fun peekFreeAt(): Double = freeAt[0]

    fun push(track: Int, end: Double) {
        if (size == tracks.size) {
            val next = tracks.size * 2
            tracks = tracks.copyOf(next)
            freeAt = freeAt.copyOf(next)
        }
        var index = size++
        tracks[index] = track
        freeAt[index] = end
        while (index > 0) {
            val parent = (index - 1) ushr 1
            if (!comesBefore(index, parent)) break
            swap(index, parent)
            index = parent
        }
    }

    fun pollTrack(): Int {
        val top = tracks[0]
        size--
        if (size > 0) {
            tracks[0] = tracks[size]
            freeAt[0] = freeAt[size]
            siftDown(0)
        }
        return top
    }

    private fun siftDown(start: Int) {
        var index = start
        while (true) {
            val left = (index shl 1) + 1
            if (left >= size) break
            val right = left + 1
            val best = if (right < size && comesBefore(right, left)) right else left
            if (!comesBefore(best, index)) break
            swap(index, best)
            index = best
        }
    }

    private fun comesBefore(a: Int, b: Int): Boolean {
        val fa = freeAt[a]
        val fb = freeAt[b]
        return fa < fb || (fa == fb && tracks[a] < tracks[b])
    }

    private fun swap(a: Int, b: Int) {
        val tt = tracks[a]
        tracks[a] = tracks[b]
        tracks[b] = tt
        val tf = freeAt[a]
        freeAt[a] = freeAt[b]
        freeAt[b] = tf
    }
}

internal class RangeMaxSegmentTree(private val length: Int) {
    private val tag = IntArray(max(4, length * 4))
    private val subMax = IntArray(max(4, length * 4))

    fun queryMax(left: Int, right: Int): Int {
        if (length <= 0 || left > right) return 0
        return query(1, 0, length - 1, left, right)
    }

    fun updateMax(left: Int, right: Int, value: Int) {
        if (length <= 0 || left > right) return
        update(1, 0, length - 1, left, right, value)
    }

    private fun query(node: Int, lo: Int, hi: Int, ql: Int, qr: Int): Int {
        if (ql <= lo && hi <= qr) return subMax[node]
        val mid = (lo + hi) ushr 1
        var best = tag[node]
        if (ql <= mid) best = max(best, query(node shl 1, lo, mid, ql, qr))
        if (qr > mid) best = max(best, query((node shl 1) + 1, mid + 1, hi, ql, qr))
        return best
    }

    private fun update(node: Int, lo: Int, hi: Int, ul: Int, ur: Int, value: Int) {
        if (value > subMax[node]) subMax[node] = value
        if (ul <= lo && hi <= ur) {
            if (value > tag[node]) tag[node] = value
            return
        }
        val mid = (lo + hi) ushr 1
        if (ul <= mid) update(node shl 1, lo, mid, ul, ur, value)
        if (ur > mid) update((node shl 1) + 1, mid + 1, hi, ul, ur, value)
    }
}

internal class CorridorObstacleIndex(
    lefts: DoubleArray,
    rights: DoubleArray,
    tops: DoubleArray,
    bottoms: DoubleArray,
) {
    private val coords: DoubleArray
    private val length: Int
    private val tagMin: DoubleArray
    private val subMin: DoubleArray
    private val tagMax: DoubleArray
    private val subMax: DoubleArray

    private var pendingTop = 0.0
    private var pendingBottom = 0.0

    init {
        val count = lefts.size
        coords = uniqueSorted(lefts, rights, count)
        length = if (coords.isEmpty()) 0 else max(1, coords.size * 2 - 1)
        val treeSize = max(4, length * 4)
        tagMin = DoubleArray(treeSize) { Double.POSITIVE_INFINITY }
        subMin = DoubleArray(treeSize) { Double.POSITIVE_INFINITY }
        tagMax = DoubleArray(treeSize) { Double.NEGATIVE_INFINITY }
        subMax = DoubleArray(treeSize) { Double.NEGATIVE_INFINITY }
        for (i in 0 until count) {
            if (lefts[i] >= rights[i]) continue
            val li = findIndex(lefts[i])
            val ri = findIndex(rights[i])
            if (li < ri) {
                pendingTop = tops[i]
                pendingBottom = bottoms[i]
                insert(1, 0, length - 1, li * 2 + 1, ri * 2 - 1)
            }
        }
    }

    fun minTopAndMaxBottom(low: Double, high: Double, fallbackMin: Double, fallbackMax: Double): Pair<Double, Double> {
        if (length <= 0 || low >= high) return fallbackMin to fallbackMax
        val ql = upperBinForLow(low)
        val qr = lowerBinForHigh(high)
        if (ql > qr) return fallbackMin to fallbackMax
        val minVal = queryMin(1, 0, length - 1, ql, qr)
        val maxVal = queryMax(1, 0, length - 1, ql, qr)
        return (if (minVal.isFinite()) minVal else fallbackMin) to (if (maxVal.isFinite()) maxVal else fallbackMax)
    }

    private fun insert(node: Int, lo: Int, hi: Int, ul: Int, ur: Int) {
        if (pendingTop < subMin[node]) subMin[node] = pendingTop
        if (pendingBottom > subMax[node]) subMax[node] = pendingBottom
        if (ul <= lo && hi <= ur) {
            if (pendingTop < tagMin[node]) tagMin[node] = pendingTop
            if (pendingBottom > tagMax[node]) tagMax[node] = pendingBottom
            return
        }
        val mid = (lo + hi) ushr 1
        if (ul <= mid) insert(node shl 1, lo, mid, ul, ur)
        if (ur > mid) insert((node shl 1) + 1, mid + 1, hi, ul, ur)
    }

    private fun queryMin(node: Int, lo: Int, hi: Int, ql: Int, qr: Int): Double {
        if (ql <= lo && hi <= qr) return subMin[node]
        val mid = (lo + hi) ushr 1
        var best = tagMin[node]
        if (ql <= mid) best = min(best, queryMin(node shl 1, lo, mid, ql, qr))
        if (qr > mid) best = min(best, queryMin((node shl 1) + 1, mid + 1, hi, ql, qr))
        return best
    }

    private fun queryMax(node: Int, lo: Int, hi: Int, ql: Int, qr: Int): Double {
        if (ql <= lo && hi <= qr) return subMax[node]
        val mid = (lo + hi) ushr 1
        var best = tagMax[node]
        if (ql <= mid) best = max(best, queryMax(node shl 1, lo, mid, ql, qr))
        if (qr > mid) best = max(best, queryMax((node shl 1) + 1, mid + 1, hi, ql, qr))
        return best
    }

    private fun upperBinForLow(low: Double): Int {
        var lo = 0
        var hi = coords.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (coords[mid] <= low) lo = mid + 1 else hi = mid
        }
        return if (lo == 0) 0 else (lo - 1) * 2 + 1
    }

    private fun lowerBinForHigh(high: Double): Int {
        var lo = 0
        var hi = coords.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (coords[mid] < high) lo = mid + 1 else hi = mid
        }
        return if (lo == 0) -1 else min(length - 1, lo * 2 - 1)
    }

    private fun findIndex(target: Double): Int {
        var lo = 0
        var hi = coords.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                coords[mid] < target -> lo = mid + 1
                coords[mid] > target -> hi = mid - 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, coords.lastIndex)
    }

    private fun uniqueSorted(lefts: DoubleArray, rights: DoubleArray, count: Int): DoubleArray {
        if (count == 0) return DoubleArray(0)
        val raw = DoubleArray(count * 2)
        for (i in 0 until count) {
            raw[i * 2] = lefts[i]
            raw[i * 2 + 1] = rights[i]
        }
        raw.sort()
        var unique = 0
        for (i in raw.indices) {
            if (unique == 0 || raw[i] != raw[unique - 1]) raw[unique++] = raw[i]
        }
        return raw.copyOf(unique)
    }
}
