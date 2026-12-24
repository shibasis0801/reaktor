package dev.shibasis.reaktor.blueprint.product.hittest

import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.product.SpatialGrid
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal class LinkGeometryView(
    val grid: SpatialGrid,
    val boxes: FloatArray,
    val points: FloatArray,
    val start: IntArray,
    val curved: BooleanArray,
    val alphas: FloatArray,
)

internal class LazyLinkTraces {
    private var linkVersion = IntArray(0)
    private var curveStamp = LongArray(0)
    private var curveTraces = arrayOfNulls<FloatArray>(0)
    private var lengthStamp = LongArray(0)
    private var lengths = FloatArray(0)
    private var geometryVersion = 0L

    var tracedLinkCount: Int = 0
        private set

    fun reset(linkCount: Int) {
        geometryVersion++
        linkVersion = IntArray(linkCount)
        curveStamp = LongArray(linkCount) { -1L }
        curveTraces = arrayOfNulls(linkCount)
        lengthStamp = LongArray(linkCount) { -1L }
        lengths = FloatArray(linkCount)
        tracedLinkCount = 0
    }

    fun invalidate(index: Int) {
        if (index !in linkVersion.indices) return
        linkVersion[index]++
        curveStamp[index] = -1L
        lengthStamp[index] = -1L
    }

    fun zoomBandFor(zoom: Float): Int = when {
        !zoom.isFinite() || zoom <= 0.5f -> 0
        zoom <= 1.5f -> 1
        else -> 2
    }

    fun hitLink(
        x: Float,
        y: Float,
        tolerance: Float,
        geometry: LinkGeometryView,
        zoomBand: Int = 0,
        wanted: (Int) -> Boolean = { true },
    ): Int {
        var best = -1
        var distance = tolerance
        geometry.grid.queryRect(
            x - tolerance,
            y - tolerance,
            x + tolerance,
            y + tolerance,
            geometry.boxes,
        ) { i ->
            if (geometry.alphas[i] <= 0f || !wanted(i)) return@queryRect
            val d = distanceToLink(i, x, y, geometry, zoomBand)
            if (d < distance || (d == distance && best >= 0 && i < best)) {
                distance = d
                best = i
            }
        }
        return best
    }

    fun distanceToLink(
        index: Int,
        x: Float,
        y: Float,
        geometry: LinkGeometryView,
        zoomBand: Int = 0,
    ): Float {
        if (!geometry.curved[index]) {
            return polylineDistance(x, y, geometry.points, geometry.start[index], geometry.start[index + 1])
        }
        val sampled = sampledCurve(index, geometry.points, geometry.start, zoomBand)
        return polylineDistance(x, y, sampled, 0, sampled.size)
    }

    fun lengthOf(index: Int, geometry: LinkGeometryView, zoomBand: Int = 0): Float {
        val stamp = stampFor(index, zoomBand)
        if (lengthStamp[index] == stamp) return lengths[index]
        val computed = if (geometry.curved[index]) {
            val sampled = sampledCurve(index, geometry.points, geometry.start, zoomBand)
            polylineLength(sampled, 0, sampled.size)
        } else {
            polylineLength(geometry.points, geometry.start[index], geometry.start[index + 1])
        }
        lengths[index] = computed
        lengthStamp[index] = stamp
        return computed
    }

    inline fun pointAt(
        index: Int,
        distance: Float,
        geometry: LinkGeometryView,
        zoomBand: Int = 0,
        use: (Float, Float) -> Unit,
    ) {
        val coords: FloatArray
        val from: Int
        val to: Int
        if (geometry.curved[index]) {
            coords = sampledCurve(index, geometry.points, geometry.start, zoomBand)
            from = 0
            to = coords.size
        } else {
            coords = geometry.points
            from = geometry.start[index]
            to = geometry.start[index + 1]
        }
        var remaining = distance
        var k = from
        while (k + 3 < to) {
            val d = hypotFloat(coords[k + 2] - coords[k], coords[k + 3] - coords[k + 1])
            if (remaining <= d) {
                val u = if (d == 0f) 0f else remaining / d
                use(coords[k] + (coords[k + 2] - coords[k]) * u, coords[k + 1] + (coords[k + 3] - coords[k + 1]) * u)
                return
            }
            remaining -= d
            k += 2
        }
        if (to > from) use(coords[to - 2], coords[to - 1])
    }

    fun sampledCurve(index: Int, points: FloatArray, start: IntArray, zoomBand: Int): FloatArray {
        val stamp = stampFor(index, zoomBand)
        val cached = curveTraces[index]
        if (cached != null && curveStamp[index] == stamp) return cached
        val target = cached ?: FloatArray(CURVE_COORDS).also { curveTraces[index] = it }
        val at = start[index]
        for (step in 0..CURVE_STEPS) {
            val t = step / CURVE_STEPS.toFloat()
            val u = 1f - t
            val a = u * u * u
            val b = 3f * u * u * t
            val c = 3f * u * t * t
            val d = t * t * t
            target[step * 2] = a * points[at] + b * points[at + 2] + c * points[at + 4] + d * points[at + 6]
            target[step * 2 + 1] = a * points[at + 1] + b * points[at + 3] + c * points[at + 5] + d * points[at + 7]
        }
        curveStamp[index] = stamp
        tracedLinkCount++
        return target
    }

    private fun stampFor(index: Int, zoomBand: Int): Long =
        (geometryVersion shl 24) xor (linkVersion[index].toLong() shl 4) xor (zoomBand.toLong() and 0xFL)

    private fun polylineDistance(x: Float, y: Float, coords: FloatArray, from: Int, to: Int): Float {
        var best = Float.POSITIVE_INFINITY
        var k = from
        while (k + 3 < to) {
            val d = segmentDistance(x, y, coords[k], coords[k + 1], coords[k + 2], coords[k + 3])
            if (d < best) best = d
            k += 2
        }
        return best
    }

    private fun polylineLength(coords: FloatArray, from: Int, to: Int): Float {
        var length = 0f
        var k = from
        while (k + 3 < to) {
            length += hypotFloat(coords[k + 2] - coords[k], coords[k + 3] - coords[k + 1])
            k += 2
        }
        return length
    }

    private fun segmentDistance(x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val lengthSq = dx * dx + dy * dy
        val u = if (lengthSq == 0f) 0f else (((x - ax) * dx + (y - ay) * dy) / lengthSq).coerceIn(0f, 1f)
        return hypotFloat(ax + u * dx - x, ay + u * dy - y)
    }

    fun hypotFloat(dx: Float, dy: Float): Float = sqrt(dx * dx + dy * dy)

    companion object {
        private const val CURVE_STEPS = 24
        private const val CURVE_COORDS = (CURVE_STEPS + 1) * 2
    }
}

internal object ClearFrameSweep {
    private const val OPEN_BIT = 1
    private const val POINT_BIT = 2

    fun computeClearRootFrames(
        frames: List<Frame>,
        frameBox: FloatArray,
        cardBox: FloatArray,
    ): BooleanArray {
        val frameCount = frames.size
        val cardCount = cardBox.size / 4
        if (frameCount == 0) return BooleanArray(0)
        val inputs = loadRects(frameBox, frameCount, cardBox, cardCount)
        val clear = BooleanArray(frameCount) { i -> frames[i].parent == null }
        if (inputs.validCount > 0) {
            val xs = collectSortedX(inputs)
            val order = collectSortedByTop(inputs)
            val tree = IntervalMaskTree(max(1, xs.size * 2 - 1))
            sweepBatches(order, inputs, xs, frameCount, clear, tree)
        }
        return clear
    }

    private fun loadRects(
        frameBox: FloatArray,
        frameCount: Int,
        cardBox: FloatArray,
        cardCount: Int,
    ): SweepInputs {
        val total = frameCount + cardCount
        val inputs = SweepInputs(total)
        inputs.copyRange(frameBox, frameCount, offset = 0)
        inputs.copyRange(cardBox, cardCount, offset = frameCount)
        return inputs
    }

    private fun sweepBatches(
        order: IntArray,
        inputs: SweepInputs,
        xs: FloatArray,
        frameCount: Int,
        clear: BooleanArray,
        tree: IntervalMaskTree,
    ) {
        var cursor = 0
        while (cursor < order.size) {
            val batchTop = inputs.tops[order[cursor]]
            var end = cursor + 1
            while (end < order.size && inputs.tops[order[end]] == batchTop) end++
            for (pos in cursor until end) {
                val id = order[pos]
                if (id >= frameCount || !clear[id]) continue
                val li = binarySearchFloat(xs, inputs.lefts[id])
                val ri = binarySearchFloat(xs, inputs.rights[id])
                val mask = if (li < ri) tree.query(li * 2 + 1, ri * 2 - 1) else tree.query(li * 2, li * 2)
                val blocked = if (li < ri) mask != 0 else (mask and OPEN_BIT) != 0
                if (blocked) clear[id] = false
            }
            for (pos in cursor until end) {
                val id = order[pos]
                val li = binarySearchFloat(xs, inputs.lefts[id])
                val ri = binarySearchFloat(xs, inputs.rights[id])
                if (li < ri) {
                    tree.mark(li * 2 + 1, ri * 2 - 1, OPEN_BIT)
                } else {
                    tree.mark(li * 2, li * 2, POINT_BIT)
                }
            }
            cursor = end
        }
    }

    private fun collectSortedX(inputs: SweepInputs): FloatArray {
        val raw = FloatArray(inputs.validCount * 2)
        var size = 0
        for (i in inputs.valid.indices) {
            if (!inputs.valid[i]) continue
            raw[size++] = inputs.lefts[i]
            raw[size++] = inputs.rights[i]
        }
        raw.sort(0, size)
        var unique = 0
        for (i in 0 until size) {
            if (unique == 0 || raw[i] != raw[unique - 1]) raw[unique++] = raw[i]
        }
        return raw.copyOf(unique)
    }

    private fun collectSortedByTop(inputs: SweepInputs): IntArray {
        val indices = ArrayList<Int>(inputs.validCount)
        for (i in inputs.valid.indices) {
            if (inputs.valid[i]) indices.add(i)
        }
        indices.sortWith(compareBy<Int>({ inputs.tops[it] }, { it }))
        return indices.toIntArray()
    }

    private fun binarySearchFloat(coords: FloatArray, target: Float): Int {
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

private class SweepInputs(total: Int) {
    val tops = FloatArray(total)
    val lefts = FloatArray(total)
    val rights = FloatArray(total)
    val valid = BooleanArray(total)
    var validCount = 0

    fun copyRange(boxes: FloatArray, count: Int, offset: Int) {
        for (i in 0 until count) {
            val base = i * 4
            val l = boxes[base]
            val t = boxes[base + 1]
            val r = boxes[base + 2]
            if (!l.isFinite() || !t.isFinite() || !r.isFinite()) continue
            val target = offset + i
            tops[target] = t
            lefts[target] = min(l, r)
            rights[target] = max(l, r)
            valid[target] = true
            validCount++
        }
    }
}

private class IntervalMaskTree(private val length: Int) {
    private val tag = IntArray(max(4, length * 4))
    private val sub = IntArray(max(4, length * 4))

    fun query(left: Int, right: Int): Int {
        if (length <= 0 || left > right) return 0
        return queryNode(1, 0, length - 1, left, right)
    }

    fun mark(left: Int, right: Int, bit: Int) {
        if (length <= 0 || left > right) return
        markNode(1, 0, length - 1, left, right, bit)
    }

    private fun queryNode(node: Int, lo: Int, hi: Int, ql: Int, qr: Int): Int {
        if (ql <= lo && hi <= qr) return sub[node]
        val mid = (lo + hi) ushr 1
        var mask = tag[node]
        if (ql <= mid) mask = mask or queryNode(node shl 1, lo, mid, ql, qr)
        if (qr > mid) mask = mask or queryNode((node shl 1) + 1, mid + 1, hi, ql, qr)
        return mask
    }

    private fun markNode(node: Int, lo: Int, hi: Int, ul: Int, ur: Int, bit: Int) {
        sub[node] = sub[node] or bit
        if (ul <= lo && hi <= ur) {
            tag[node] = tag[node] or bit
            return
        }
        val mid = (lo + hi) ushr 1
        if (ul <= mid) markNode(node shl 1, lo, mid, ul, ur, bit)
        if (ur > mid) markNode((node shl 1) + 1, mid + 1, hi, ul, ur, bit)
    }
}
