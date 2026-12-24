package dev.shibasis.reaktor.surface

import kotlin.math.max
import kotlin.math.min

data class TreemapValue(val key: String, val bytes: Long)
data class TreemapCell(val key: String, val bytes: Long, val x: Double, val y: Double, val width: Double, val height: Double)

fun treemap(values: List<TreemapValue>, width: Double, height: Double): List<TreemapCell> {
    require(width.isFinite() && height.isFinite() && width >= 0 && height >= 0)
    val count = values.size
    val seen = HashSet<String>((count * 4) / 3 + 2)
    var total = 0.0
    for (i in 0 until count) {
        val value = values[i]
        require(seen.add(value.key))
        require(value.bytes >= 0)
        total += value.bytes.toDouble()
    }
    if (total == 0.0 || width == 0.0 || height == 0.0) return values.map { TreemapCell(it.key, it.bytes, 0.0, 0.0, 0.0, 0.0) }
    val scale = width * height / total
    val pending = ArrayList<TreemapValue>(count)
    for (i in 0 until count) {
        val value = values[i]
        if (value.bytes > 0) pending.add(value)
    }
    pending.sortByDescending { it.bytes }
    val placed = HashMap<String, TreemapCell>((pending.size * 4) / 3 + 2)
    var x = 0.0
    var y = 0.0
    var w = width
    var h = height
    var cursor = 0
    val pendingSize = pending.size
    while (cursor < pendingSize) {
        val side = min(w, h)
        val sideSq = side * side
        val rowStart = cursor
        val firstArea = pending[cursor].bytes * scale
        var rowSum = firstArea
        var rowMin = firstArea
        var rowMax = firstArea
        var currentWorst = max(sideSq * rowMax / (rowSum * rowSum), (rowSum * rowSum) / (sideSq * rowMin))
        cursor++
        while (cursor < pendingSize) {
            val nextArea = pending[cursor].bytes * scale
            val candSum = rowSum + nextArea
            val candMin = min(rowMin, nextArea)
            val candMax = max(rowMax, nextArea)
            val candWorst = max(sideSq * candMax / (candSum * candSum), (candSum * candSum) / (sideSq * candMin))
            if (candWorst <= currentWorst) {
                rowSum = candSum
                rowMin = candMin
                rowMax = candMax
                currentWorst = candWorst
                cursor++
            } else {
                break
            }
        }
        val rowLast = cursor - 1
        if (w >= h) {
            val strip = (rowSum / h).coerceAtMost(w)
            var top = y
            for (index in rowStart..rowLast) {
                val item = pending[index]
                val length = if (index == rowLast) y + h - top else item.bytes * scale / strip
                placed[item.key] = TreemapCell(item.key, item.bytes, x, top, strip, length)
                top += length
            }
            x += strip
            w = (w - strip).coerceAtLeast(0.0)
        } else {
            val strip = (rowSum / w).coerceAtMost(h)
            var left = x
            for (index in rowStart..rowLast) {
                val item = pending[index]
                val length = if (index == rowLast) x + w - left else item.bytes * scale / strip
                placed[item.key] = TreemapCell(item.key, item.bytes, left, y, length, strip)
                left += length
            }
            y += strip
            h = (h - strip).coerceAtLeast(0.0)
        }
    }
    return values.map { placed[it.key] ?: TreemapCell(it.key, it.bytes, 0.0, 0.0, 0.0, 0.0) }
}

data class TreemapNode(val key: String, val bytes: Long, val children: List<TreemapNode> = emptyList())

data class NestedTreemapCell(
    val key: String,
    val bytes: Long,
    val depth: Int,
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val group: Boolean,
)

fun nestedTreemap(
    root: TreemapNode,
    width: Double,
    height: Double,
    header: Double = 18.0,
    inset: Double = 2.0,
    minimum: Double = 4.0,
    depth: Int = 3,
    limit: Int = Int.MAX_VALUE,
): List<NestedTreemapCell> {
    require(width.isFinite() && height.isFinite() && width >= 0 && height >= 0)
    require(header >= 0 && inset >= 0 && minimum >= 0 && depth >= 0 && limit >= 1)
    val cells = ArrayList<NestedTreemapCell>()
    fun place(node: TreemapNode, level: Int, x: Double, y: Double, w: Double, h: Double) {
        val innerWidth = w - 2 * inset
        val innerHeight = h - header - inset
        val children = node.children.filter { it.bytes > 0 }
        val open = level < depth && children.isNotEmpty() && innerWidth >= minimum && innerHeight >= minimum
        cells += NestedTreemapCell(node.key, node.bytes, level, x, y, w, h, open)
        if (!open) return
        val placed = treemap(children.map { TreemapValue(it.key, it.bytes) }, innerWidth, innerHeight)
        children.forEachIndexed { index, child ->
            val cell = placed[index]
            if (cell.width >= minimum && cell.height >= minimum) place(child, level + 1, x + inset + cell.x, y + header + cell.y, cell.width, cell.height)
        }
    }
    place(root, 0, 0.0, 0.0, width, height)
    if (cells.size <= limit) return cells
    val kept = cells.indices.sortedWith(compareByDescending<Int> { cells[it].width * cells[it].height }.thenBy { it }).take(limit).sorted()
    return kept.map { cells[it] }
}
