package dev.shibasis.reaktor.blueprint.product

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpatialGridTest {
    @Test
    fun uniformGridMatchesLinearScanAcrossSixThousandBoxesInVisibleTime() {
        val count = 6_000
        val random = Random(20261210)
        val boxes = FloatArray(count * 4)
        for (i in 0 until count) {
            val left = random.nextFloat() * 48_000f - 8_000f
            val top = random.nextFloat() * 32_000f - 4_000f
            val width = if (i % 25 == 0) 680f else 180f + random.nextFloat() * 140f
            val height = if (i % 40 == 0) 620f else 80f + random.nextFloat() * 90f
            boxes[i * 4] = left
            boxes[i * 4 + 1] = top
            boxes[i * 4 + 2] = left + width
            boxes[i * 4 + 3] = top + height
        }

        val grid = SpatialGrid(SpatialGrid.DEFAULT_CELL_SIZE)
        assertEquals(512f, grid.cellSize)
        grid.rebuild(boxes, count)

        for (probe in 0 until 200) {
            val pick = random.nextInt(count)
            val px = (boxes[pick * 4] + boxes[pick * 4 + 2]) * 0.5f
            val py = (boxes[pick * 4 + 1] + boxes[pick * 4 + 3]) * 0.5f
            val expected = linearTopHit(px, py, boxes, count)
            val actual = grid.topHit(px, py, boxes)
            assertEquals(expected, actual, "Point hit mismatch at probe $probe ($px, $py)")
            assertTrue(
                grid.lastVisitedCandidates < count / 10,
                "Point lookup must inspect only local cell, visited=${grid.lastVisitedCandidates}",
            )
        }

        for (probe in 0 until 100) {
            val left = random.nextFloat() * 44_000f - 6_000f
            val top = random.nextFloat() * 28_000f - 3_000f
            val right = left + 1_440f
            val bottom = top + 900f
            val expected = linearRectHits(left, top, right, bottom, boxes, count)
            val actual = HashSet<Int>()
            grid.queryRect(left, top, right, bottom, boxes) { actual += it }
            assertEquals(expected, actual, "Viewport rect mismatch at probe $probe")
            assertTrue(
                grid.lastVisitedCandidates < count / 5,
                "Viewport culling must touch O(visible), visited=${grid.lastVisitedCandidates} vs total=$count",
            )
        }
    }

    @Test
    fun incrementalUpdateMovesBoxAcrossCellBoundariesCleanly() {
        val boxes = floatArrayOf(
            10f, 10f, 200f, 120f,
            1_200f, 1_200f, 1_400f, 1_320f,
        )
        val grid = SpatialGrid()
        grid.rebuild(boxes, 2)
        assertEquals(0, grid.topHit(50f, 50f, boxes))

        val oldL = boxes[0]
        val oldT = boxes[1]
        val oldR = boxes[2]
        val oldB = boxes[3]
        boxes[0] = 2_400f
        boxes[1] = 2_400f
        boxes[2] = 2_600f
        boxes[3] = 2_520f
        grid.update(0, oldL, oldT, oldR, oldB, boxes[0], boxes[1], boxes[2], boxes[3])

        assertEquals(-1, grid.topHit(50f, 50f, boxes))
        assertEquals(0, grid.topHit(2_500f, 2_450f, boxes))
    }

    private fun linearTopHit(x: Float, y: Float, boxes: FloatArray, count: Int): Int {
        for (i in count - 1 downTo 0) {
            val base = i * 4
            if (x >= boxes[base] && x <= boxes[base + 2] && y >= boxes[base + 1] && y <= boxes[base + 3]) {
                return i
            }
        }
        return -1
    }

    private fun linearRectHits(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        boxes: FloatArray,
        count: Int,
    ): Set<Int> {
        val hits = HashSet<Int>()
        for (i in 0 until count) {
            val base = i * 4
            if (boxes[base + 2] >= left && boxes[base] <= right && boxes[base + 3] >= top && boxes[base + 1] <= bottom) {
                hits += i
            }
        }
        return hits
    }
}
