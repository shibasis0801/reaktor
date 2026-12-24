package dev.shibasis.reaktor.blueprint.product

import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.blueprint.canvas.Area
import kotlin.math.ceil
import kotlin.math.floor

internal class MinimapRaster private constructor(
    val columns: Int,
    val rows: Int,
    val blocks: List<IntArray>,
) {
    val count: Int get() = blocks.sumOf { it.size / 4 }

    companion object {
        fun of(boxes: List<Bounds>, tone: IntArray, tones: Int, extent: Area, columns: Int, rows: Int): MinimapRaster {
            require(tone.size == boxes.size && columns > 0 && rows > 0)
            val cells = IntArray(columns * rows)
            val across = columns / extent.width
            val down = rows / extent.height
            boxes.forEachIndexed { i, box ->
                val left = floor((box.x - extent.x) * across).toInt().coerceIn(0, columns - 1)
                val right = ceil((box.x + box.width - extent.x) * across).toInt().coerceIn(left + 1, columns)
                val top = floor((box.y - extent.y) * down).toInt().coerceIn(0, rows - 1)
                val bottom = ceil((box.y + box.height - extent.y) * down).toInt().coerceIn(top + 1, rows)
                for (row in top until bottom) cells.fill(tone[i] + 1, row * columns + left, row * columns + right)
            }
            return MinimapRaster(columns, rows, merge(cells, columns, rows, tones))
        }

        private fun merge(cells: IntArray, columns: Int, rows: Int, tones: Int): List<IntArray> {
            val out = List(tones) { ArrayList<Int>() }
            var open = HashMap<Long, Int>()
            for (row in 0 until rows) {
                val next = HashMap<Long, Int>()
                var column = 0
                while (column < columns) {
                    val mark = cells[row * columns + column]
                    var end = column + 1
                    while (end < columns && cells[row * columns + end] == mark) end++
                    if (mark > 0) {
                        val key = (mark.toLong() shl 40) or (column.toLong() shl 20) or end.toLong()
                        val blocks = out[mark - 1]
                        val held = open[key]
                        if (held != null) {
                            blocks[held + 1] = row + 1
                            next[key] = held
                        } else {
                            next[key] = blocks.size
                            blocks += listOf(row, row + 1, column, end)
                        }
                    }
                    column = end
                }
                open = next
            }
            return out.map { it.toIntArray() }
        }
    }
}
