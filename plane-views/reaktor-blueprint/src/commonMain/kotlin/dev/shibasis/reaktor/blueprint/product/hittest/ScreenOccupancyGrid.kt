package dev.shibasis.reaktor.blueprint.product.hittest

import androidx.compose.ui.geometry.Rect
import kotlin.math.floor

internal class ScreenOccupancyGrid(private val cellSizePx: Float = DEFAULT_CELL_SIZE_PX) {
    private val inverseCell = 1f / cellSizePx
    private val cells = HashMap<Long, IntArrayList>()
    private var boxes = FloatArray(64)
    private var boxCount = 0
    private var seenStamp = IntArray(16)
    private var stamp = 0

    fun clear() {
        cells.clear()
        boxCount = 0
    }

    fun overlaps(rect: Rect): Boolean = overlaps(rect.left, rect.top, rect.right, rect.bottom)

    fun overlaps(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        if (boxCount == 0) return false
        val cx0 = cell(left)
        val cy0 = cell(top)
        val cx1 = cell(right)
        val cy1 = cell(bottom)
        val mark = nextStamp()
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val bucket = cells[pack(cx, cy)] ?: continue
                if (bucketOverlaps(bucket, mark, left, top, right, bottom)) return true
            }
        }
        return false
    }

    fun insert(rect: Rect) {
        insert(rect.left, rect.top, rect.right, rect.bottom)
    }

    fun insert(left: Float, top: Float, right: Float, bottom: Float) {
        val index = boxCount++
        val needed = boxCount * 4
        if (needed > boxes.size) boxes = boxes.copyOf(maxOf(needed, boxes.size * 2))
        if (boxCount > seenStamp.size) seenStamp = IntArray(maxOf(boxCount, seenStamp.size * 2))
        val base = index * 4
        boxes[base] = left
        boxes[base + 1] = top
        boxes[base + 2] = right
        boxes[base + 3] = bottom
        val cx0 = cell(left)
        val cy0 = cell(top)
        val cx1 = cell(right)
        val cy1 = cell(bottom)
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                cells.getOrPut(pack(cx, cy)) { IntArrayList() }.add(index)
            }
        }
    }

    private fun bucketOverlaps(
        bucket: IntArrayList,
        mark: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): Boolean {
        for (slot in 0 until bucket.size) {
            val id = bucket.items[slot]
            if (seenStamp[id] == mark) continue
            seenStamp[id] = mark
            val base = id * 4
            if (left < boxes[base + 2] && right > boxes[base] && top < boxes[base + 3] && bottom > boxes[base + 1]) {
                return true
            }
        }
        return false
    }

    private fun nextStamp(): Int {
        stamp++
        if (stamp == Int.MAX_VALUE) {
            seenStamp.fill(0)
            stamp = 1
        }
        return stamp
    }

    private fun cell(value: Float): Int = floor(value * inverseCell).toInt()

    private fun pack(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFF_FFFFL)

    companion object {
        const val DEFAULT_CELL_SIZE_PX = 32f
    }
}

private class IntArrayList {
    var items = IntArray(4)
    var size = 0

    fun add(value: Int) {
        if (size == items.size) items = items.copyOf(items.size * 2)
        items[size++] = value
    }
}
