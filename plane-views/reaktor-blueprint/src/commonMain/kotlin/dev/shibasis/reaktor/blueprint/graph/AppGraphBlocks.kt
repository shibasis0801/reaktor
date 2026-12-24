package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.FrameEdge
import dev.shibasis.reaktor.blueprint.Lanes
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.graph.core.Digraph
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln

internal class AppGraphBlocks(private val order: Digraph, private val aspect: Double) {
    class Entry(val key: String?, val label: String, val nodes: List<BlueprintNode>, val muted: Boolean = false)

    private val before = order.edges.groupBy({ it.second }, { it.first })

    private class Grid(val columns: List<List<BlueprintNode>>, val centered: Boolean = false) {
        val widths = columns.map { column -> column.maxOf { BlueprintEngine.cardWidth(it) } }
        val columnHeights = columns.map { column -> span(column.map { BlueprintEngine.cardHeight(it) }, Row) }
        val innerWidth = span(widths, Column)
        val innerHeight = columnHeights.maxOfOrNull { it } ?: 0.0
        val width = maxOf(BlueprintEngine.CardWidth, innerWidth) + 2 * Inset
        val height = Head + innerHeight + Inset

        fun leftOffset(column: Int): Double = widths.take(column).sumOf { it + Column }

        fun topOffset(column: Int, row: Int): Double {
            val col = columns[column]
            val base = if (centered) (innerHeight - columnHeights[column]) / 2.0 else 0.0
            return base + col.take(row).sumOf { BlueprintEngine.cardHeight(it) + Row }
        }
    }

    private inner class Block(val entry: Entry) {
        val framed = entry.key != null
        val grids: List<Grid> = if (framed) wrapped(entry.nodes) else listOf(Grid(listOf(entry.nodes)))
        val width = if (framed) maxOf(BlueprintEngine.CardWidth, grids.maxOfOrNull { it.innerWidth } ?: 0.0) + 2 * Inset else grids.single().widths.single()
        val height = if (framed) Head + span(grids.map { it.innerHeight }, WrapRowGap) + Inset else grids.single().columnHeights.single()
        var x = 0.0
        var y = 0.0

        private fun gridTop(gridIndex: Int): Double = y + Head + grids.take(gridIndex).sumOf { it.innerHeight + WrapRowGap }

        fun left(gridIndex: Int, column: Int): Double = x + Inset + grids[gridIndex].leftOffset(column)

        fun top(gridIndex: Int, column: Int, row: Int): Double = gridTop(gridIndex) + grids[gridIndex].topOffset(column, row)

        fun across(gridIndex: Int): List<Street> {
            val grid = grids[gridIndex]
            return (0..grid.columns.size).map { column ->
                when (column) {
                    0 -> Street(true, x + Inset / 2, Inset)
                    grid.columns.size -> Street(true, x + width - Inset / 2, Inset)
                    else -> Street(true, left(gridIndex, column) - Column / 2, Column)
                }
            }
        }

        val along: List<Street> by lazy {
            buildList {
                add(Street(false, y + (BlueprintEngine.FrameTop + Head) / 2, Head - BlueprintEngine.FrameTop))
                grids.indices.forEach { gridIndex ->
                    val grid = grids[gridIndex]
                    val topY = gridTop(gridIndex)
                    val maxRows = grid.columns.maxOfOrNull { it.size } ?: 0
                    for (row in 1 until maxRows) {
                        val rowY = grid.columns.mapNotNull { col ->
                            col.getOrNull(row)?.let { topY + grid.topOffset(grid.columns.indexOf(col), row) }
                        }.minOrNull()
                        if (rowY != null) add(Street(false, rowY - Row / 2, Row))
                    }
                    if (gridIndex + 1 < grids.size) {
                        add(Street(false, topY + grid.innerHeight + WrapRowGap / 2, WrapRowGap))
                    }
                }
                add(Street(false, y + height - Inset / 2, Inset))
            }
        }

        fun wrapStreet(fromGrid: Int, toGrid: Int): Street {
            val lower = minOf(fromGrid, toGrid)
            val topY = gridTop(lower) + grids[lower].innerHeight
            return Street(false, topY + WrapRowGap / 2, WrapRowGap)
        }

        fun cards(): List<Card> = grids.flatMapIndexed { gridIndex, grid ->
            grid.columns.flatMapIndexed { column, nodes ->
                nodes.mapIndexed { row, node ->
                    Card(
                        node.id,
                        if (framed) left(gridIndex, column) else x,
                        if (framed) top(gridIndex, column, row) else y,
                        BlueprintEngine.cardWidth(node),
                        BlueprintEngine.cardHeight(node),
                        BlueprintEngine.pinsOf(node),
                        node.folded,
                        node.lane,
                        node.pinHeader,
                    )
                }
            }
        }

        fun frame() = Frame(
            checkNotNull(entry.key),
            entry.label,
            x,
            y,
            width,
            height,
            entry.nodes.mapTo(LinkedHashSet()) { it.id },
            emptyList(),
            entry.muted,
            lanes = Lanes.Ranks,
        )
    }

    private class Spot(val band: Int, val row: Int, val shelf: Int, val block: Block, val gridIndex: Int, val column: Int)

    private class PlacedRow(val shelves: List<List<Block>>, val top: Double, val bottom: Double)

    fun layout(request: LayoutRequest, bands: List<List<Entry>>, edges: List<BlueprintEdge>, bundles: Boolean): GraphLayout {
        var top = Gap
        val placed = bands.filter { it.isNotEmpty() }.map { entries ->
            val rows = arrangeBand(entries.map { Block(it) })
            val placedRows = rows.map { rowShelves ->
                var left = Gap
                var rowHeight = 0.0
                rowShelves.forEach { shelf ->
                    var y = top
                    shelf.forEach { block ->
                        block.x = left
                        block.y = y
                        y += block.height + Gap
                    }
                    rowHeight = maxOf(rowHeight, y - Gap - top)
                    left += shelf.maxOf { it.width } + Gap
                }
                val placedRow = PlacedRow(rowShelves, top, top + rowHeight)
                top += rowHeight + BandRowGap
                placedRow
            }
            top += Gap
            placedRows
        }
        val blocks = placed.flatMap { bandRows -> bandRows.flatMap { row -> row.shelves.flatten() } }
        val cards = LinkedHashMap<String, Card>().apply { blocks.forEach { block -> block.cards().forEach { put(it.id, it) } } }
        val spots = HashMap<String, Spot>()
        placed.forEachIndexed { band, bandRows ->
            bandRows.forEachIndexed { rowIndex, placedRow ->
                placedRow.shelves.forEachIndexed { shelfIndex, shelf ->
                    shelf.forEach { block ->
                        block.grids.forEachIndexed { gridIndex, grid ->
                            grid.columns.forEachIndexed { column, nodes ->
                                nodes.forEach { spots[it.id] = Spot(band, rowIndex, shelfIndex, block, gridIndex, column) }
                            }
                        }
                    }
                }
            }
        }
        val joined = BlueprintEngine.join(edges, cards.mapValues { it.value.pins }, bundles)
        val traces = joined.associateWith { edge -> route(edge, cards, spots, placed) }
        separate(traces.values.filterNotNull())
        val links = joined.map { edge ->
            val trace = traces[edge]
            val start = BlueprintEngine.anchor(cards, edge.from, edge.fromPort, true)
            val points = trace?.points() ?: if (edge.from == edge.to) listOf(start) else BlueprintEngine.bezier(start, BlueprintEngine.anchor(cards, edge.to, edge.toPort, false))
            Link(
                edge.id,
                edge.from,
                edge.to,
                edge.fromPort,
                edge.toPort,
                edge.kind,
                edge.members,
                points,
                reversed = edge.reversed,
                family = edge.family,
                curve = trace == null && edge.from != edge.to,
            )
        }
        return GraphLayout(
            request,
            cards,
            blocks.filter { it.framed }.map { it.frame() },
            links,
            (blocks.maxOfOrNull { it.x + it.width } ?: 0.0) + Gap,
            (blocks.maxOfOrNull { it.y + it.height } ?: 0.0) + Gap,
        )
    }

    private fun route(edge: FrameEdge, cards: Map<String, Card>, spots: Map<String, Spot>, bands: List<List<PlacedRow>>): Trace? {
        val from = spots[edge.from] ?: return null
        val to = spots[edge.to] ?: return null
        if (edge.from == edge.to || edge.curved || from.band != to.band) return null
        val start = BlueprintEngine.anchor(cards, edge.from, edge.fromPort, true)
        val end = BlueprintEngine.anchor(cards, edge.to, edge.toPort, false)
        val trace = Trace(start)
        fun nearest(streets: List<Street>, a: Double, b: Double) = streets.minBy { abs(a - it.at) + abs(it.at - b) }
        if (from.block === to.block) {
            val leave = from.block.across(from.gridIndex)[from.column + 1]
            val arrive = to.block.across(to.gridIndex)[to.column]
            trace.across(leave.at)
            if (from.gridIndex != to.gridIndex) {
                val street = from.block.wrapStreet(from.gridIndex, to.gridIndex)
                trace.along(street.at, leave)
                trace.across(arrive.at, street)
            } else if (leave != arrive) {
                val street = nearest(from.block.along, start.second, end.second)
                trace.along(street.at, leave)
                trace.across(arrive.at, street)
            }
            trace.along(end.second, arrive)
            trace.across(end.first)
            return trace
        }
        val bandRows = bands[from.band]
        fun gate(row: PlacedRow, shelf: Int): Street =
            if (shelf < row.shelves.size) Street(true, row.shelves[shelf].first().x - Gap / 2, Gap)
            else Street(true, row.shelves.last().let { last -> last.first().x + last.maxOf { it.width } } + Gap / 2, Gap)
        fun passages(shelf: List<Block>): List<Street> = listOf(Street(false, shelf.first().y - Gap / 2, Gap)) +
            shelf.zipWithNext { a, b -> Street(false, (a.y + a.height + b.y) / 2, b.y - a.y - a.height) } +
            shelf.last().let { Street(false, it.y + it.height + Gap / 2, Gap) }

        val fromRow = bandRows[from.row]
        val toRow = bandRows[to.row]
        val exit = gate(fromRow, from.shelf + 1)
        val entrance = gate(toRow, to.shelf)
        val fromGrid = from.block.grids[from.gridIndex]
        var y = if (!from.block.framed || from.column == fromGrid.columns.lastIndex) {
            start.second.also { trace.across(exit.at) }
        } else {
            val leave = from.block.across(from.gridIndex)[from.column + 1]
            val street = nearest(from.block.along, start.second, end.second)
            trace.across(leave.at)
            trace.along(street.at, leave)
            trace.across(exit.at, street)
            street.at
        }
        val inside = if (!to.block.framed || to.column == 0) null else nearest(to.block.along, y, end.second)
        val arriveAt = inside?.at ?: end.second
        if (from.row == to.row) {
            val shelves = fromRow.shelves
            fun cross(shelf: Int, west: Boolean) {
                val passage = nearest(passages(shelves[shelf]), y, arriveAt)
                trace.along(passage.at, if (west) gate(fromRow, shelf + 1) else gate(fromRow, shelf))
                trace.across((if (west) gate(fromRow, shelf) else gate(fromRow, shelf + 1)).at, passage)
                y = passage.at
            }
            if (to.shelf > from.shelf) (from.shelf + 1 until to.shelf).forEach { cross(it, false) }
            else (from.shelf downTo to.shelf).forEach { cross(it, true) }
        } else if (abs(to.row - from.row) == 1) {
            val gutterY = if (to.row > from.row) {
                (fromRow.bottom + toRow.top) / 2.0
            } else {
                (toRow.bottom + fromRow.top) / 2.0
            }
            val gutter = Street(false, gutterY, BandRowGap)
            trace.along(gutter.at, exit)
            trace.across(entrance.at, gutter)
        } else {
            val rightEdge = bandRows.maxOf { row ->
                row.shelves.last().let { last -> last.first().x + last.maxOf { it.width } }
            } + Gap / 2
            val outGutterY = if (to.row > from.row) (fromRow.bottom + bandRows[from.row + 1].top) / 2.0 else (bandRows[from.row - 1].bottom + fromRow.top) / 2.0
            val inGutterY = if (to.row > from.row) (bandRows[to.row - 1].bottom + toRow.top) / 2.0 else (toRow.bottom + bandRows[to.row + 1].top) / 2.0
            val outGutter = Street(false, outGutterY, BandRowGap)
            val margin = Street(true, rightEdge, Gap)
            val inGutter = Street(false, inGutterY, BandRowGap)
            trace.along(outGutter.at, exit)
            trace.across(margin.at, outGutter)
            trace.along(inGutter.at, margin)
            trace.across(entrance.at, inGutter)
        }
        trace.along(arriveAt, entrance)
        if (inside != null) {
            val arrive = to.block.across(to.gridIndex)[to.column]
            trace.across(arrive.at, inside)
            trace.along(end.second, arrive)
        }
        trace.across(end.first)
        return trace
    }

    private fun separate(traces: List<Trace>) {
        val held = LinkedHashMap<Street, MutableList<Pair<Trace, Int>>>()
        traces.forEach { trace -> trace.streets.forEachIndexed { at, street -> if (street != null) held.getOrPut(street) { ArrayList() } += trace to at } }
        held.forEach { (street, segments) ->
            val spans = segments.map { (trace, at) ->
                val (a, b) = if (street.vertical) trace.ys[at] to trace.ys[at + 1] else trace.xs[at] to trace.xs[at + 1]
                minOf(a, b) to maxOf(a, b)
            }
            val ends = ArrayList<Double>()
            val lanes = IntArray(segments.size)
            segments.indices.sortedWith(compareBy({ spans[it].first }, { spans[it].second })).forEach { index ->
                val free = ends.indexOfFirst { it + Lane < spans[index].first }
                lanes[index] = if (free >= 0) free.also { ends[it] = spans[index].second } else ends.size.also { ends += spans[index].second }
            }
            if (ends.size < 2) return@forEach
            val pitch = minOf(Lane, (street.room - Lane) / (ends.size - 1))
            segments.forEachIndexed { index, (trace, at) ->
                val offset = (lanes[index] - (ends.size - 1) / 2.0) * pitch
                if (street.vertical) {
                    trace.xs[at] += offset
                    trace.xs[at + 1] += offset
                } else {
                    trace.ys[at] += offset
                    trace.ys[at + 1] += offset
                }
            }
        }
    }

    private fun wrapped(nodes: List<BlueprintNode>): List<Grid> {
        if (nodes.isEmpty()) return listOf(Grid(emptyList()))
        val ranks = order.columns(nodes.map { listOf(it.id) })
        if (ranks.distinct().size > 1) return wrappedRanked(nodes, ranks)
        return listOf(wrappedLoose(nodes))
    }

    private fun wrappedRanked(nodes: List<BlueprintNode>, ranks: List<Int>): List<Grid> {
        val ranked = ordered(nodes, ranks) { listOf(it.id) }
        val tallest = ranked.maxOf { it.size }
        val columns = if (tallest <= MaxParallelRows) {
            ranked
        } else {
            val candidates = (MaxParallelRows..tallest).toList()
            candidates.map { rows -> Grid(ranked.flatMap { it.chunked(rows) }) }
                .minWith(compareBy({ it.width * it.height * stretch(it.width / it.height) }, { skew(it.width, it.height, FrameAspect) }))
                .columns
        }
        val centered = columns.size >= 2 && columns.any { it.size > 1 }
        if (columns.size <= MaxChainColumns) return listOf(Grid(columns, centered))
        val subRowCount = ceil(columns.size / MaxChainColumns.toDouble()).toInt()
        val base = columns.size / subRowCount
        val extra = columns.size % subRowCount
        var cursor = 0
        return List(subRowCount) { index ->
            val count = base + if (index < extra) 1 else 0
            val slice = columns.subList(cursor, cursor + count)
            cursor += count
            Grid(slice, centered = slice.size >= 2 && slice.any { it.size > 1 })
        }
    }

    private fun wrappedLoose(nodes: List<BlueprintNode>): Grid {
        val maxCols = nodes.size
        val candidates = if (maxCols <= 24) (1..maxCols) else {
            val root = kotlin.math.sqrt(maxCols.toDouble()).toInt().coerceAtLeast(1)
            ((1..12) + ((root - 6).coerceAtLeast(1)..(root + 8).coerceAtMost(maxCols)) + listOf(maxCols)).distinct().sorted()
        }
        return candidates.map { cols ->
            val columns = List(cols) { ArrayList<BlueprintNode>() }
            nodes.forEachIndexed { index, node -> columns[index % cols] += node }
            Grid(columns.filter { it.isNotEmpty() }, centered = false)
        }.minWith(compareBy({ it.width * it.height * stretch(it.width / it.height) }, { skew(it.width, it.height, FrameAspect) }))
    }

    private fun stretch(aspect: Double) = maxOf(1.0, aspect / WidestFrame).let { it * it } * maxOf(1.0, NarrowestFrame / aspect).let { it * it }

    private fun arrangeBand(blocks: List<Block>): List<List<List<Block>>> {
        val ranked = ordered(blocks, order.columns(blocks.map { block -> block.entry.nodes.map { it.id } })) { block -> block.entry.nodes.map { it.id } }
        val tallest = blocks.maxOf { it.height }
        val total = blocks.sumOf { it.height + Gap }
        val blockArea = blocks.sumOf { it.width * it.height }
        val shelfCandidates = (generateSequence(tallest) { it * 1.18 }.takeWhile { it < total } + total)
            .map { limit -> stacked(ranked, limit) }
            .distinctBy { shelves -> shelves.map { it.size } }
            .toList()
        var bestRows: List<List<List<Block>>> = listOf(shelfCandidates.first())
        var bestScore = Double.POSITIVE_INFINITY
        var bestArea = Double.POSITIVE_INFINITY
        shelfCandidates.forEach { shelves ->
            val shelfWidths = shelves.map { shelf -> shelf.maxOf { it.width } }
            val maxRows = minOf(shelves.size, MaxBandRows)
            for (rowCount in 1..maxRows) {
                val candidate = if (rowCount == 1) listOf(shelves) else partitionRows(shelves, shelfWidths, rowCount)
                val totalWidth = candidate.maxOf { row -> span(row.map { shelf -> shelf.maxOf { it.width } }, Gap) }
                val totalHeight = span(candidate.map { row -> row.maxOf { shelf -> span(shelf.map { it.height }, Gap) } }, BandRowGap)
                val area = totalWidth * totalHeight
                val fillRatio = (blockArea / maxOf(area, 1.0)).coerceIn(0.05, 1.0)
                val score = skew(totalWidth, totalHeight, aspect) + (candidate.size - 1) * RowWrapPenalty + (1.0 - fillRatio) * WastePenalty
                if (score < bestScore - 1e-6 || (abs(score - bestScore) <= 1e-6 && area < bestArea)) {
                    bestScore = score
                    bestArea = area
                    bestRows = candidate
                }
            }
        }
        return bestRows
    }

    private fun partitionRows(shelves: List<List<Block>>, widths: List<Double>, rowCount: Int): List<List<List<Block>>> {
        val count = shelves.size
        if (rowCount <= 1 || count <= 1) return listOf(shelves)
        if (count > ExactPartitionLimit) return greedyPartitionRows(shelves, widths, rowCount)
        val prefix = DoubleArray(count + 1)
        for (i in 0 until count) prefix[i + 1] = prefix[i] + widths[i]
        fun rangeWidth(from: Int, to: Int): Double = prefix[to] - prefix[from] + Gap * (to - from - 1).coerceAtLeast(0)
        val dp = Array(rowCount + 1) { DoubleArray(count + 1) { Double.POSITIVE_INFINITY } }
        val split = Array(rowCount + 1) { IntArray(count + 1) }
        dp[0][0] = 0.0
        for (r in 1..rowCount) {
            for (end in r..count) {
                var best = Double.POSITIVE_INFINITY
                var bestStart = r - 1
                for (start in (r - 1) until end) {
                    val cost = maxOf(dp[r - 1][start], rangeWidth(start, end))
                    if (cost < best) {
                        best = cost
                        bestStart = start
                    }
                }
                dp[r][end] = best
                split[r][end] = bestStart
            }
        }
        val rows = ArrayList<List<List<Block>>>(rowCount)
        var cursor = count
        for (r in rowCount downTo 1) {
            val start = split[r][cursor]
            rows += shelves.subList(start, cursor)
            cursor = start
        }
        rows.reverse()
        return rows
    }

    private fun greedyPartitionRows(shelves: List<List<Block>>, widths: List<Double>, rowCount: Int): List<List<List<Block>>> {
        var low = widths.max()
        var high = span(widths, Gap)
        repeat(24) {
            val mid = (low + high) / 2.0
            if (packWidth(shelves, widths, mid).size <= rowCount) high = mid else low = mid
        }
        return packWidth(shelves, widths, high)
    }

    private fun packWidth(shelves: List<List<Block>>, widths: List<Double>, limit: Double): List<List<List<Block>>> = buildList {
        var row = ArrayList<List<Block>>()
        var width = 0.0
        shelves.forEachIndexed { index, shelf ->
            val w = widths[index]
            if (row.isNotEmpty() && width + Gap + w > limit) {
                add(row)
                row = ArrayList()
                width = 0.0
            }
            width += (if (row.isEmpty()) 0.0 else Gap) + w
            row += shelf
        }
        if (row.isNotEmpty()) add(row)
    }

    private fun stacked(ranked: List<List<Block>>, limit: Double): List<List<Block>> = buildList {
        ranked.forEach { rank ->
            var shelf = ArrayList<Block>()
            var height = 0.0
            rank.forEach { block ->
                if (shelf.isNotEmpty() && height + Gap + block.height > limit) {
                    add(shelf)
                    shelf = ArrayList()
                    height = 0.0
                }
                height += (if (shelf.isEmpty()) 0.0 else Gap) + block.height
                shelf += block
            }
            if (shelf.isNotEmpty()) add(shelf)
        }
    }

    private fun <T> ordered(items: List<T>, ranks: List<Int>, leaves: (T) -> List<String>): List<List<T>> {
        val position = HashMap<String, Double>()
        return items.indices.groupBy { ranks[it] }.entries.sortedBy { it.key }.map { (_, indices) ->
            val placed = indices.sortedWith(compareBy({ barycenter(leaves(items[it]), position) }, { it }))
            placed.forEachIndexed { at, index -> leaves(items[index]).forEach { position[it] = (at + .5) / placed.size } }
            placed.map(items::get)
        }
    }

    private fun barycenter(ids: List<String>, position: Map<String, Double>): Double =
        ids.flatMap { before[it].orEmpty() }.mapNotNull(position::get).takeIf { it.isNotEmpty() }?.average() ?: Double.MAX_VALUE

    private data class Street(val vertical: Boolean, val at: Double, val room: Double)

    private class Trace(start: Pair<Double, Double>) {
        val xs = arrayListOf(start.first)
        val ys = arrayListOf(start.second)
        val streets = ArrayList<Street?>()

        fun across(x: Double, street: Street? = null) = to(x, ys.last(), street)

        fun along(y: Double, street: Street? = null) = to(xs.last(), y, street)

        private fun to(x: Double, y: Double, street: Street?) {
            if (x == xs.last() && y == ys.last()) return
            val last = streets.lastIndex
            if (last >= 0 && (xs[last] == xs[last + 1]) == (x == xs.last())) {
                xs[last + 1] = x
                ys[last + 1] = y
                if (streets[last] != street) streets[last] = null
                return
            }
            xs += x
            ys += y
            streets += street
        }

        fun points(): List<Pair<Double, Double>> = xs.indices.map { xs[it] to ys[it] }
    }

    companion object {
        const val Column = BlueprintEngine.LayerGap
        const val Row = 32.0
        const val WrapRowGap = 64.0
        const val BandRowGap = 108.0
        const val Inset = 28.0
        const val Head = BlueprintEngine.FrameTop + 18.0
        const val Gap = BlueprintEngine.GroupGap
        const val Lane = 6.0
        const val FrameAspect = 1.85
        const val WidestFrame = 3.2
        const val NarrowestFrame = .55
        private const val MaxParallelRows = 6
        private const val MaxChainColumns = 6
        private const val MaxBandRows = 12
        private const val ExactPartitionLimit = 48
        private const val RowWrapPenalty = 0.16
        private const val WastePenalty = 0.28
    }
}

private fun span(values: List<Double>, gap: Double) = values.sum() + gap * (values.size - 1).coerceAtLeast(0)

private fun skew(width: Double, height: Double, target: Double) = abs(ln(width / height.coerceAtLeast(1.0)) - ln(target))
