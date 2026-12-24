package dev.shibasis.reaktor.blueprint.product

import kotlin.math.floor

internal class SpatialGrid(val cellSize: Float = DEFAULT_CELL_SIZE) {
    init {
        require(cellSize > 0f) { "Spatial grid cell size must be positive" }
    }

    private val inverseCell = 1f / cellSize
    private val cells = HashMap<Long, CellBucket>()
    private val oversized = ArrayList<Int>()
    private var seenStamp = IntArray(0)
    private var stamp = 0
    private var itemCount = 0

    var lastVisitedCandidates: Int = 0
        private set

    fun clear() {
        cells.clear()
        oversized.clear()
        itemCount = 0
        lastVisitedCandidates = 0
    }

    fun rebuild(boxes: FloatArray, count: Int = boxes.size / 4) {
        cells.clear()
        oversized.clear()
        itemCount = count
        if (seenStamp.size < count) {
            seenStamp = IntArray(maxOf(count, 64))
        }
        for (index in 0 until count) {
            insertIndex(index, boxes[index * 4], boxes[index * 4 + 1], boxes[index * 4 + 2], boxes[index * 4 + 3])
        }
    }

    fun update(
        index: Int,
        oldLeft: Float,
        oldTop: Float,
        oldRight: Float,
        oldBottom: Float,
        newLeft: Float,
        newTop: Float,
        newRight: Float,
        newBottom: Float,
    ) {
        val oldValid = isValidBox(oldLeft, oldTop, oldRight, oldBottom)
        val newValid = isValidBox(newLeft, newTop, newRight, newBottom)
        if (!oldValid && !newValid) return
        if (oldValid && newValid) {
            val ocx0 = cellCoord(oldLeft)
            val ocy0 = cellCoord(oldTop)
            val ocx1 = cellCoord(oldRight)
            val ocy1 = cellCoord(oldBottom)
            val ncx0 = cellCoord(newLeft)
            val ncy0 = cellCoord(newTop)
            val ncx1 = cellCoord(newRight)
            val ncy1 = cellCoord(newBottom)
            if (ocx0 == ncx0 && ocy0 == ncy0 && ocx1 == ncx1 && ocy1 == ncy1) return
        }
        if (oldValid) {
            removeIndex(index, oldLeft, oldTop, oldRight, oldBottom)
        }
        if (newValid) {
            insertIndex(index, newLeft, newTop, newRight, newBottom)
        }
    }

    fun topHit(
        x: Float,
        y: Float,
        boxes: FloatArray,
        predicate: (Int) -> Boolean = { true },
    ): Int {
        if (!x.isFinite() || !y.isFinite()) {
            lastVisitedCandidates = 0
            return -1
        }
        val bucket = cells[packCell(cellCoord(x), cellCoord(y))]
        var visited = 0
        var best = -1
        if (bucket != null) {
            visited += bucket.size
            for (slot in 0 until bucket.size) {
                val index = bucket.items[slot]
                if (index <= best || !predicate(index)) continue
                val base = index * 4
                if (x >= boxes[base] && x <= boxes[base + 2] && y >= boxes[base + 1] && y <= boxes[base + 3]) {
                    best = index
                }
            }
        }
        for (i in 0 until oversized.size) {
            visited += 1
            val index = oversized[i]
            if (index <= best || !predicate(index)) continue
            val base = index * 4
            if (x >= boxes[base] && x <= boxes[base + 2] && y >= boxes[base + 1] && y <= boxes[base + 3]) {
                best = index
            }
        }
        lastVisitedCandidates = visited
        return best
    }

    fun queryRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        boxes: FloatArray,
        onHit: (Int) -> Unit,
    ) {
        if (itemCount == 0 || !isValidBox(left, top, right, bottom)) {
            lastVisitedCandidates = 0
            return
        }
        val cx0 = cellCoord(left)
        val cy0 = cellCoord(top)
        val cx1 = cellCoord(right)
        val cy1 = cellCoord(bottom)
        val spanX = cx1.toLong() - cx0.toLong() + 1L
        val spanY = cy1.toLong() - cy0.toLong() + 1L
        val queryMark = nextStamp()
        var visited = 0
        if (spanX > 0L && spanY > 0L && spanX <= MAX_DIRECT_SPAN && spanY <= MAX_DIRECT_SPAN &&
            spanX * spanY <= cells.size.toLong() * 2L + 16L
        ) {
            for (cy in cy0..cy1) {
                for (cx in cx0..cx1) {
                    val bucket = cells[packCell(cx, cy)] ?: continue
                    visited += visitBucket(bucket, queryMark, left, top, right, bottom, boxes, onHit)
                }
            }
        } else {
            for ((packed, bucket) in cells) {
                val cx = unpackX(packed)
                val cy = unpackY(packed)
                if (cx < cx0 || cx > cx1 || cy < cy0 || cy > cy1) continue
                visited += visitBucket(bucket, queryMark, left, top, right, bottom, boxes, onHit)
            }
        }
        for (i in 0 until oversized.size) {
            visited += 1
            val index = oversized[i]
            if (seenStamp[index] == queryMark) continue
            seenStamp[index] = queryMark
            if (overlaps(boxes, index * 4, left, top, right, bottom)) {
                onHit(index)
            }
        }
        lastVisitedCandidates = visited
    }

    fun collectRectSorted(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        boxes: FloatArray,
        target: IntArray,
    ): Pair<IntArray, Int> {
        var buffer = target
        var count = 0
        queryRect(left, top, right, bottom, boxes) { index ->
            if (count == buffer.size) {
                buffer = buffer.copyOf(maxOf(32, buffer.size * 2))
            }
            buffer[count++] = index
        }
        if (count > 1) {
            buffer.sort(0, count)
        }
        return buffer to count
    }

    private fun overlaps(
        boxes: FloatArray,
        base: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): Boolean = boxes[base + 2] >= left && boxes[base] <= right && boxes[base + 3] >= top && boxes[base + 1] <= bottom

    private fun visitBucket(
        bucket: CellBucket,
        queryMark: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        boxes: FloatArray,
        onHit: (Int) -> Unit,
    ): Int {
        val size = bucket.size
        for (slot in 0 until size) {
            val index = bucket.items[slot]
            if (seenStamp[index] == queryMark) continue
            seenStamp[index] = queryMark
            if (overlaps(boxes, index * 4, left, top, right, bottom)) {
                onHit(index)
            }
        }
        return size
    }

    private fun insertIndex(index: Int, left: Float, top: Float, right: Float, bottom: Float) {
        if (!isValidBox(left, top, right, bottom)) return
        val cx0 = cellCoord(left)
        val cy0 = cellCoord(top)
        val cx1 = cellCoord(right)
        val cy1 = cellCoord(bottom)
        if (spansTooManyCells(cx0, cy0, cx1, cy1)) {
            oversized += index
        } else {
            insertRange(index, cx0, cy0, cx1, cy1)
        }
    }

    private fun removeIndex(index: Int, left: Float, top: Float, right: Float, bottom: Float) {
        val cx0 = cellCoord(left)
        val cy0 = cellCoord(top)
        val cx1 = cellCoord(right)
        val cy1 = cellCoord(bottom)
        if (spansTooManyCells(cx0, cy0, cx1, cy1)) {
            oversized.remove(index)
        } else {
            removeRange(index, cx0, cy0, cx1, cy1)
        }
    }

    private fun isValidBox(left: Float, top: Float, right: Float, bottom: Float): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() && right >= left && bottom >= top

    private fun spansTooManyCells(cx0: Int, cy0: Int, cx1: Int, cy1: Int): Boolean {
        val spanX = cx1.toLong() - cx0.toLong() + 1L
        val spanY = cy1.toLong() - cy0.toLong() + 1L
        return spanX <= 0L || spanY <= 0L || spanX > MAX_ITEM_CELLS || spanY > MAX_ITEM_CELLS ||
            spanX * spanY > MAX_ITEM_CELLS
    }

    private fun insertRange(index: Int, cx0: Int, cy0: Int, cx1: Int, cy1: Int) {
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val key = packCell(cx, cy)
                val bucket = cells.getOrPut(key) { CellBucket() }
                bucket.add(index)
            }
        }
    }

    private fun removeRange(index: Int, cx0: Int, cy0: Int, cx1: Int, cy1: Int) {
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val key = packCell(cx, cy)
                val bucket = cells[key] ?: continue
                bucket.remove(index)
                if (bucket.size == 0) cells.remove(key)
            }
        }
    }

    private fun nextStamp(): Int {
        stamp += 1
        if (stamp == Int.MAX_VALUE) {
            seenStamp.fill(0)
            stamp = 1
        }
        return stamp
    }

    private fun cellCoord(value: Float): Int = floor(value * inverseCell).toInt()

    private class CellBucket {
        var items = IntArray(4)
        var size = 0

        fun add(index: Int) {
            if (size == items.size) {
                items = items.copyOf(items.size * 2)
            }
            items[size++] = index
        }

        fun remove(index: Int) {
            for (slot in 0 until size) {
                if (items[slot] == index) {
                    items[slot] = items[--size]
                    return
                }
            }
        }
    }

    companion object {
        const val DEFAULT_CELL_SIZE = 512f
        private const val MAX_DIRECT_SPAN = 4096L
        private const val MAX_ITEM_CELLS = 256L

        private fun packCell(cx: Int, cy: Int): Long =
            (cx.toLong() shl 32) or (cy.toLong() and 0xFFFF_FFFFL)

        private fun unpackX(packed: Long): Int = (packed shr 32).toInt()

        private fun unpackY(packed: Long): Int = packed.toInt()
    }
}
