package dev.shibasis.reaktor.blueprint.layout

import dev.shibasis.reaktor.blueprint.BlueprintBody
import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.FrameLayouter
import dev.shibasis.reaktor.blueprint.Lanes
import dev.shibasis.reaktor.blueprint.LayoutOptions
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.inner
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

fun <K> BlueprintEngine.navigationLayout(key: K, groups: List<BlueprintGroup>, edges: List<BlueprintEdge>, root: String?, aspect: Double, ordering: Set<String> = edges.mapTo(hashSetOf()) { it.id }, outlets: Map<String, Pair<Double, Double>> = emptyMap()): BlueprintLayout<K> {
    fun leaves(group: BlueprintGroup): List<BlueprintNode> = group.nodes.flatMap { node -> node.inner?.let(::leaves) ?: listOf(node) }
    val ranks = linkedMapOf<String, Int>()
    val pending = ArrayDeque<String>()
    root?.let { ranks[it] = 0; pending.add(it) }
    val outgoing = edges.filter { it.id in ordering }.groupBy { it.from }
    fun visit() {
        while (pending.isNotEmpty()) {
            val from = pending.removeFirst()
            outgoing[from].orEmpty().forEach { edge -> if (edge.to !in ranks) { ranks[edge.to] = ranks.getValue(from) + 1; pending.add(edge.to) } }
        }
    }
    visit()
    groups.flatMap(::leaves).forEach { node ->
        if (node.id !in ranks) { ranks[node.id] = 1; pending.add(node.id); visit() }
    }
    val forward = edges.filter { it.id in ordering && ranks.getValue(it.to) > ranks.getValue(it.from) }
    fun rank(group: BlueprintGroup) = leaves(group).minOfOrNull { ranks.getValue(it.id) } ?: Int.MAX_VALUE
    fun ordered(group: BlueprintGroup): BlueprintGroup {
        if (group.nodes.any { it.inner != null }) return group.copy(lanes = Lanes.Free,
            nodes = group.nodes.sortedBy { it.inner?.let(::rank) ?: ranks.getValue(it.id) }
                .map { node -> node.copy(group = node.inner?.let(::ordered)) })
        var column = 0
        val nodes = group.nodes.groupBy { ranks.getValue(it.id) }.entries.sortedBy { it.key }.flatMap { (_, layer) ->
            val lanes = balancedLanes(layer.map(::cardHeight), aspect)
            layer.mapIndexed { index, node -> node.copy(lane = column + lanes[index]) }
                .also { column += (lanes.maxOrNull() ?: 0) + 1 }
        }
        return group.copy(nodes = nodes, lanes = Lanes.Columns)
    }
    val ranked = groups.sortedBy(::rank).map(::ordered)
    val owner = ranked.flatMap { group -> leaves(group).map { it.id to group.key } }.toMap()
    val inside = forward.filter { owner[it.from] == owner[it.to] }
    val laid = layout(key, ranked, inside, aspect, layouter = LayeredFrameLayouter, options = LayoutOptions(hints = 0, ordered = true))
    val links = navigationLinks(edges, laid.cards, outlets)
    val members = HashMap<String, Set<String>>()
    fun remember(group: BlueprintGroup) {
        members[group.key] = leaves(group).mapTo(linkedSetOf()) { it.id }
        group.nodes.mapNotNull { it.inner }.forEach(::remember)
    }
    ranked.forEach(::remember)
    return laid.copy(frames = laid.frames.map { it.copy(nodes = members[it.key].orEmpty()) }, links = links)
}

fun <K> BlueprintEngine.aroundLayout(key: K, frame: String, label: String, centre: String, callers: List<String>, destinations: List<String>,
    edges: List<BlueprintEdge>, rows: Int, aspect: Double, outlets: Map<String, Pair<Double, Double>> = emptyMap(),
    bodies: Map<String, BlueprintBody> = emptyMap()): BlueprintLayout<K> {
    val ids = callers + centre + destinations
    fun width(id: String) = maxOf(CardWidth, bodies[id]?.width ?: 0.0)
    fun height(id: String) = maxOf(cardHeight(rows), HeaderHeight + (bodies[id]?.height ?: 0.0))
    val cellWidth = ids.maxOf(::width)
    val cellHeight = ids.maxOf(::height)
    val across = cellWidth + LayerGap * 2
    val down = cellHeight + CardGap * 2
    fun columns(count: Int, per: Int) = (count + per - 1) / per
    val per = (1..maxOf(1, callers.size, destinations.size)).minBy { per ->
        abs(ln((columns(callers.size, per) + 1 + columns(destinations.size, per)) * across / (per * down) / aspect))
    }
    val content = minOf(per, maxOf(1, callers.size, destinations.size)) * down - CardGap * 2
    val cards = LinkedHashMap<String, Card>()
    fun place(ids: List<String>, first: Int) = ids.chunked(per).forEachIndexed { column, stack ->
        val top = FrameTop + (content - (stack.size * down - CardGap * 2)) / 2
        stack.forEachIndexed { row, id ->
            val cardWidth = width(id)
            val cardHeight = height(id)
            cards[id] = Card(id, FrameSide + (first + column) * across + (cellWidth - cardWidth) / 2,
                top + row * down + (cellHeight - cardHeight) / 2, cardWidth, cardHeight, emptyList(), 0)
        }
    }
    val left = columns(callers.size, per)
    place(callers, 0)
    place(listOf(centre), left)
    place(destinations, left + 1)
    val width = FrameSide * 2 + (left + 1 + columns(destinations.size, per)) * across - LayerGap * 2
    val tall = FrameTop + content + FrameSide
    return BlueprintLayout(key, cards, listOf(Frame(frame, label, 0.0, 0.0, width, tall, cards.keys, emptyList(), false)),
        navigationLinks(edges, cards, outlets), width, tall)
}

private fun navigationLinks(edges: List<BlueprintEdge>, cards: Map<String, Card>, outlets: Map<String, Pair<Double, Double>>): List<Link> {
    val boxes = cards.values.toList()
    return edges.mapNotNull { edge ->
        val from = cards[edge.from] ?: return@mapNotNull null
        val to = cards[edge.to] ?: return@mapNotNull null
        val outlet = outlets[edge.id]
        val sy = outlet?.second?.let { from.y + BlueprintEngine.HeaderHeight + (from.height - BlueprintEngine.HeaderHeight) * it } ?: (from.y + BlueprintEngine.HeaderHeight / 2)
        val route = navigationPath(from.x + from.width, sy, to.x, to.y + BlueprintEngine.HeaderHeight / 2, boxes)
        val points = if (outlet == null) route else listOf(from.x + from.width * outlet.first to sy) + route
        Link(edge.id, edge.from, edge.to, edge.fromPort, edge.toPort, edge.kind, listOf(edge.id), points, reversed = edge.reversed)
    }
}

private fun navigationPath(sx: Double, sy: Double, tx: Double, ty: Double, boxes: List<Card>): List<Pair<Double, Double>> {
    val gap = BlueprintEngine.CardGap / 2
    val xs = (boxes.flatMap { listOf(it.x - gap, it.x + it.width + gap) } + listOf(sx, tx)).distinct().sorted()
    val ys = (boxes.flatMap { listOf(it.y - gap, it.y + it.height + gap) } + listOf(sy, ty)).distinct().sorted()
    fun index(x: Double, y: Double) = ys.indexOf(y) * xs.size + xs.indexOf(x)
    fun clear(ax: Double, ay: Double, bx: Double, by: Double): Boolean {
        var i = 0
        while (i < boxes.size) {
            val box = boxes[i++]
            val crosses = if (ax == bx) ax > box.x + .01 && ax < box.x + box.width - .01 && maxOf(ay, by) > box.y + .01 && minOf(ay, by) < box.y + box.height - .01
                else ay > box.y + .01 && ay < box.y + box.height - .01 && maxOf(ax, bx) > box.x + .01 && minOf(ax, bx) < box.x + box.width - .01
            if (crosses) return false
        }
        return true
    }
    val source = index(sx, sy); val target = index(tx, ty)
    val distance = DoubleArray(xs.size * ys.size) { Double.POSITIVE_INFINITY }
    val before = IntArray(distance.size) { -1 }
    var heapIds = IntArray(32)
    var heapCosts = DoubleArray(32)
    var heapSize = 0
    fun push(id: Int, value: Double) {
        if (heapSize == heapIds.size) {
            heapIds = heapIds.copyOf(heapSize * 2)
            heapCosts = heapCosts.copyOf(heapSize * 2)
        }
        var i = heapSize++
        while (i > 0) {
            val p = (i - 1) / 2
            if (heapCosts[p] <= value) break
            heapIds[i] = heapIds[p]; heapCosts[i] = heapCosts[p]; i = p
        }
        heapIds[i] = id; heapCosts[i] = value
    }
    fun pop(): Int {
        val result = heapIds[0]
        val last = --heapSize
        if (heapSize > 0) {
            val id = heapIds[last]; val cost = heapCosts[last]
            var i = 0
            while (i * 2 + 1 < heapSize) {
                var child = i * 2 + 1
                if (child + 1 < heapSize && heapCosts[child + 1] < heapCosts[child]) child++
                if (cost <= heapCosts[child]) break
                heapIds[i] = heapIds[child]; heapCosts[i] = heapCosts[child]; i = child
            }
            heapIds[i] = id; heapCosts[i] = cost
        }
        return result
    }
    distance[source] = 0.0; push(source, 0.0)
    while (heapSize > 0) {
        val cost = heapCosts[0]
        val at = pop()
        if (cost != distance[at]) continue
        if (at == target) break
        val x = at % xs.size; val y = at / xs.size
        for (direction in 0..3) {
            val id = when (direction) {
                0 -> if (x > 0) at - 1 else continue
                1 -> if (x + 1 < xs.size) at + 1 else continue
                2 -> if (y > 0) at - xs.size else continue
                else -> if (y + 1 < ys.size) at + xs.size else continue
            }
            val nx = id % xs.size; val ny = id / xs.size
            if (!clear(xs[x], ys[y], xs[nx], ys[ny])) continue
            val value = cost + abs(xs[x] - xs[nx]) + abs(ys[y] - ys[ny])
            if (value < distance[id]) { distance[id] = value; before[id] = at; push(id, value) }
        }
    }
    check(distance[target].isFinite()) { "No obstacle-free navigation path" }
    val path = generateSequence(target) { before[it].takeIf { parent -> parent >= 0 } }.map { xs[it % xs.size] to ys[it / xs.size] }.toList().asReversed()
    return path.filterIndexed { index, p -> index == 0 || index == path.lastIndex || (path[index - 1].first != p.first || path[index + 1].first != p.first) && (path[index - 1].second != p.second || path[index + 1].second != p.second) }
}

fun <K> BlueprintLayout<K>.navigationFocus(group: String): BlueprintLayout<K> {
    val frame = frames.firstOrNull { it.key == group } ?: return this
    fun inside(p: Pair<Double, Double>) = p.first in frame.x..(frame.x + frame.width) && p.second in frame.y..(frame.y + frame.height)
    fun stub(points: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val result = arrayListOf(points.first())
        for ((a, b) in points.zipWithNext()) {
            if (inside(b)) { result += b; continue }
            val end = if (a.first == b.first) a.first to (if (b.second < frame.y) frame.y - 24 else frame.y + frame.height + 24)
                else (if (b.first < frame.x) frame.x - 24 else frame.x + frame.width + 24) to a.second
            result += end
            break
        }
        return result
    }
    return copy(links = links.map { link ->
        val from = link.from in frame.nodes; val to = link.to in frame.nodes
        when {
            from && !to -> link.copy(points = stub(link.trace), curve = false)
            to && !from -> link.copy(points = stub(link.trace.asReversed()).asReversed(), curve = false)
            else -> link
        }
    })
}

fun linkDistance(link: Link, x: Double, y: Double): Double = link.trace.zipWithNext().minOfOrNull { (a, b) ->
    val dx = b.first - a.first; val dy = b.second - a.second
    val t = if (dx == 0.0 && dy == 0.0) 0.0 else (((x - a.first) * dx + (y - a.second) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
    hypot(x - a.first - t * dx, y - a.second - t * dy)
} ?: Double.POSITIVE_INFINITY
