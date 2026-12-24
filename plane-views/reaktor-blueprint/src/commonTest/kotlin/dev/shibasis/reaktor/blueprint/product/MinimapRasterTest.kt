package dev.shibasis.reaktor.blueprint.product

import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.canvas.Area
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MinimapRasterTest {
    private fun card(id: String, x: Double, y: Double, width: Double = 220.0, height: Double = 88.0) =
        Card(id, x, y, width, height, emptyList(), 0)

    private fun painted(raster: MinimapRaster): IntArray {
        val grid = IntArray(raster.columns * raster.rows)
        raster.blocks.forEachIndexed { tone, quads ->
            for (at in quads.indices step 4) {
                for (row in quads[at] until quads[at + 1]) {
                    for (column in quads[at + 2] until quads[at + 3]) {
                        assertEquals(0, grid[row * raster.columns + column], "Blocks never overlap")
                        grid[row * raster.columns + column] = tone + 1
                    }
                }
            }
        }
        return grid
    }

    @Test fun everyCardStaysVisibleEvenWhenSmallerThanOneCell() {
        val cards = listOf(card("tiny", 10.0, 10.0, 1.0, 1.0), card("wide", 2_000.0, 900.0, 3_000.0, 40.0))
        val extent = Area(0.0, 0.0, 6_000.0, 3_000.0)
        val raster = MinimapRaster.of(cards, intArrayOf(0, 1), 2, extent, 60, 30)
        val grid = painted(raster)
        cards.forEachIndexed { i, card ->
            val column = floor((card.x - extent.x) * 60 / extent.width).toInt()
            val row = floor((card.y - extent.y) * 30 / extent.height).toInt()
            assertEquals(i + 1, grid[row * 60 + column], "${card.id} must own its first cell")
        }
    }

    @Test fun blocksCoverExactlyTheCellsTheCardsMark() {
        val cards = (0 until 40).map { card("c$it", (it % 8) * 300.0, (it / 8) * 140.0) }
        val tone = IntArray(cards.size) { it % 3 }
        val extent = Area(0.0, 0.0, 2_400.0, 700.0)
        val raster = MinimapRaster.of(cards, tone, 3, extent, 96, 28)
        val expected = IntArray(96 * 28)
        cards.forEachIndexed { i, card ->
            val left = floor(card.x * 96 / 2_400.0).toInt()
            val right = kotlin.math.ceil((card.x + card.width) * 96 / 2_400.0).toInt().coerceAtMost(96)
            val top = floor(card.y * 28 / 700.0).toInt()
            val bottom = kotlin.math.ceil((card.y + card.height) * 28 / 700.0).toInt().coerceAtMost(28)
            for (row in top until bottom) for (column in left until right) expected[row * 96 + column] = tone[i] + 1
        }
        assertEquals(expected.toList(), painted(raster).toList())
    }

    @Test fun aTallCardIsOneBlockNotOneRunPerRow() {
        val raster = MinimapRaster.of(listOf(card("tall", 0.0, 0.0, 100.0, 1_000.0)), intArrayOf(0), 1,
            Area(0.0, 0.0, 1_000.0, 1_000.0), 50, 50)
        assertEquals(1, raster.count)
        assertEquals(listOf(0, 50, 0, 5), raster.blocks.single().toList())
    }

    @Test fun drawingCostFollowsThePixelsNotTheCardCount() {
        val cards = (0 until 5_000).map { card("n$it", (it % 100) * 240.0, (it / 100) * 110.0) }
        val extent = Area(0.0, 0.0, 24_000.0, 5_500.0)
        val raster = MinimapRaster.of(cards, IntArray(cards.size) { it % 4 }, 4, extent, 208, 48)
        assertTrue(raster.count <= 208 * 48, "Never more blocks than cells: ${raster.count}")
        assertTrue(raster.count < cards.size, "5,000 cards fold into fewer blocks: ${raster.count}")
        val single = MinimapRaster.of(cards, IntArray(cards.size), 1, extent, 208, 48)
        assertTrue(single.count <= 48, "One tone over a filled grid is at most one block per row: ${single.count}")
    }
}
