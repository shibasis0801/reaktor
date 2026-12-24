package dev.shibasis.reaktor.blueprint

import dev.shibasis.reaktor.blueprint.layout.Layered
import dev.shibasis.reaktor.blueprint.layout.LayeredAlign
import dev.shibasis.reaktor.blueprint.layout.LayeredEdge
import dev.shibasis.reaktor.blueprint.layout.LayeredFrameLayouter
import dev.shibasis.reaktor.blueprint.layout.LayeredNode
import dev.shibasis.reaktor.blueprint.layout.LayeredPort
import dev.shibasis.reaktor.blueprint.layout.LayeredResult
import dev.shibasis.reaktor.blueprint.layout.LayeredSpacing
import dev.shibasis.reaktor.blueprint.layout.WireSlots
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt

object BlueprintEngine {
    // Retain primitive coordinates rather than a Pair and two boxed Doubles for every route sample.
    private class PackedPoints(val coordinates: DoubleArray) : AbstractList<Pair<Double, Double>>() {
        override val size get() = coordinates.size / 2
        override fun get(index: Int) = coordinates[index * 2] to coordinates[index * 2 + 1]
    }

    private fun transformPoints(points: List<Pair<Double, Double>>, x: (Double) -> Double, y: (Double) -> Double): List<Pair<Double, Double>> {
        val coordinates = DoubleArray(points.size * 2)
        val packed = (points as? PackedPoints)?.coordinates
        points.indices.forEach { index ->
            val point = if (packed == null) points[index] else null
            coordinates[index * 2] = x(packed?.get(index * 2) ?: point!!.first)
            coordinates[index * 2 + 1] = y(packed?.get(index * 2 + 1) ?: point!!.second)
        }
        return PackedPoints(coordinates)
    }

    const val CardWidth = 272.0
    const val HeaderHeight = 46.0
    const val RowHeight = 18.0
    const val FooterHeight = 8.0
    const val ProseHeaderHeight = 112.0
    const val ProseFooterHeight = 36.0
    const val FrameTop = 40.0
    const val FrameSide = 18.0
    const val GroupGap = 64.0
    const val LayerGap = 72.0
    const val CardGap = 18.0
    const val KitVersion = "blueprint-kit-1"
    const val ElkVersion = "0.12.0"
    const val DoorSize = 4.0
    private const val WrapAt = 12
    private const val ColumnGap = 40.0
    private const val ParallelBundleThreshold = 3

    private data class EdgePairKey(
        val kind: LinkKind,
        val from: String,
        val to: String,
        val reversed: Boolean,
        val curved: Boolean,
    )

    private fun encodeKey(parts: List<String?>): String =
        parts.joinToString("") { part -> part?.let { "${it.length}:$it" } ?: "-:" }

    internal class Block(val group: BlueprintGroup, val layout: FrameLayout) {
        val width = layout.width + 2 * FrameSide
        val height = layout.height + FrameTop + FrameSide
    }

    fun <K> layout(
        key: K,
        groups: List<BlueprintGroup>,
        edges: List<BlueprintEdge>,
        aspect: Double,
        layouter: FrameLayouter = DefaultFrameLayouter,
        options: LayoutOptions = LayoutOptions(),
    ): BlueprintLayout<K> = when (val policy = options.geometryPolicy) {
        GeometryPolicy.Automatic -> BlueprintPlan(groups, edges, options).let { plan ->
            plan.assemble(key, plan.laid { requests -> requests.map(layouter::lay) }, aspect)
        }

        is GeometryPolicy.Anchored -> BlueprintPolicyLayout.layoutAnchored(key, groups, edges, policy)

        is GeometryPolicy.Schematic -> BlueprintPolicyLayout.layoutSchematic(key, groups, edges, policy)
    }

    fun <K> open(
        before: BlueprintLayout<K>,
        expanded: BlueprintLayout<K>,
        summary: String,
        reflowOutside: Boolean = false,
    ): BlueprintOpening<K> {
        val folded = before.cards.getValue(summary)
        require(folded.folded > 0) { "Open requires a folded group" }
        val members = before.cardOf.filterValues { it == summary }.keys
        require(members.isNotEmpty() && before.cardOf.keys == expanded.cardOf.keys) { "Open must preserve source identities" }
        val inside = members.mapTo(HashSet()) { expanded.cardOf.getValue(it) }
        require(summary !in inside) { "The requested group is still folded" }
        val outside = before.cards - summary
        require(expanded.cards.keys - inside == outside.keys) { "Open changes another group's projection" }
        require(before.cardOf.filterKeys { it !in members } == expanded.cardOf.filterKeys { it !in members }) { "Open changes outside ownership" }
        require((before.links.flatMap { it.members } + before.foldedLinks.keys).sorted() == (expanded.links.flatMap { it.members } + expanded.foldedLinks.keys).sorted()) { "Open must preserve source relationships" }
        val frameId = summary.removePrefix("summary:").removePrefix("members:")
        val frame = expanded.frames.single { it.key == frameId }
        val framesById = expanded.frames.associateBy { it.key }
        fun within(candidate: Frame): Boolean = generateSequence(candidate) { it.parent?.let(framesById::get) }.any { it.key == frameId }
        val membersOnly = summary.startsWith("summary:members:")
        val selected = expanded.cards.values.filter { it.id in inside }
        val left = if (membersOnly) selected.minOf { it.x } - FrameSide else frame.x
        val top = if (membersOnly) selected.minOf { it.y } - FrameTop else frame.y
        val width = if (membersOnly) selected.maxOf { it.x + it.width } - left + FrameSide else frame.width
        val height = if (membersOnly) selected.maxOf { it.y + it.height } - top + FrameSide else frame.height
        val dx = folded.x - left
        val dy = folded.y + folded.height - top
        val introduced = expanded.cards.filterKeys { it in inside }.mapValues { (_, card) -> card.copy(x = card.x + dx, y = card.y + dy) }
        fun overlaps(a: Bounds, b: Bounds) = a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
        val grownFrame = frame.copy(x = folded.x, y = folded.y, width = maxOf(width, folded.width), height = height + folded.height,
            nodes = if (membersOnly) inside else frame.nodes)
        val covered = outside.values.filter { overlaps(grownFrame, it) }.associate { it.id to
            (minOf(grownFrame.x + grownFrame.width, it.x + it.width) - maxOf(grownFrame.x, it.x)) *
                (minOf(grownFrame.y + grownFrame.height, it.y + it.height) - maxOf(grownFrame.y, it.y)) }
        val untouched = before.links.filter { it.from != summary && it.to != summary }
        val coveredRoutes = untouched.filter { link -> link.trace.zipWithNext().any { (a, b) -> crosses(a, b, grownFrame) } }.mapTo(HashSet()) { it.id }
        val cards = outside + introduced
        val oldMembers = before.links.flatMap { link -> link.members.map { it to link } }.toMap()
        val links = untouched + expanded.links.filter { it.from in inside || it.to in inside }.map { link ->
            val internal = link.from in inside && link.to in inside
            if (internal) link.copy(points = translate(link.points, dx, dy))
            else {
                val previous = link.members.map { oldMembers.getValue(it) }.distinctBy { it.id }.single()
                val outbound = link.from in inside
                val exterior = openExterior(if (outbound) previous.trace else previous.trace.asReversed(), grownFrame)
                val source = if (outbound) anchor(cards, link.from, link.fromPort, true) else exterior.first()
                val target = if (outbound) exterior.first() else anchor(cards, link.to, link.toPort, false)
                val visibleOutside = outside.values.filter { it.id !in covered && it.id != link.from && it.id != link.to }
                val extension = openRoute(source, target, introduced.values.filter { it.id != link.from && it.id != link.to } + visibleOutside)
                link.copy(points = if (outbound) extension + exterior.drop(1) else exterior.asReversed().dropLast(1) + extension,
                    curve = false, cross = true)
            }
        }
        val parent = before.frames.firstOrNull { summary in it.nodes }
        val addedFrames = expanded.frames.filter { !membersOnly && within(it) }.map { nested ->
            if (nested.key == frameId) grownFrame.copy(parent = parent?.key)
            else nested.copy(x = nested.x + dx, y = nested.y + dy)
        }
        val addedIds = addedFrames.mapTo(HashSet()) { it.key }
        val frames = before.frames.filter { it.key !in addedIds }.map { original -> original.copy(
            nodes = original.nodes - summary + if (membersOnly && original.key == frameId) inside else emptySet()) }.toMutableList()
        frames += addedFrames
        val byId = frames.associateBy { it.key }
        val ancestors = generateSequence(parent) { it.parent?.let(byId::get) }.mapTo(HashSet()) { it.key }
        val right = grownFrame.x + grownFrame.width
        val bottom = grownFrame.y + grownFrame.height
        val grown = frames.map { original -> if (original.key in ancestors) original.copy(
            width = maxOf(original.width, right + FrameSide - original.x), height = maxOf(original.height, bottom + FrameSide - original.y)) else original }
        val points = links.flatMap { it.points }
        val layout = BlueprintLayout(expanded.key, cards, grown, links,
            maxOf(before.width, grown.maxOfOrNull { it.x + it.width } ?: 0.0, points.maxOfOrNull { it.first } ?: 0.0),
            maxOf(before.height, grown.maxOfOrNull { it.y + it.height } ?: 0.0, points.maxOfOrNull { it.second } ?: 0.0),
            before.layoutFailures + expanded.layoutFailures, expanded.cardOf, expanded.foldedLinks)
        val resultFrame = grownFrame.copy(parent = if (membersOnly) frame.parent else parent?.key)
        if (reflowOutside && covered.isNotEmpty()) {
            val settled = dev.shibasis.reaktor.blueprint.layout.StickyRegionLayouter.settle(before, layout)
            val settledFrame = settled.frames.firstOrNull { it.key == resultFrame.key } ?: resultFrame
            return BlueprintOpening(settled, settledFrame, emptyMap(), emptySet())
        }
        return BlueprintOpening(layout, resultFrame, covered, coveredRoutes)
    }

    private fun openExterior(points: List<Pair<Double, Double>>, frame: Frame): List<Pair<Double, Double>> {
        fun inside(p: Pair<Double, Double>) = p.first in frame.x..(frame.x + frame.width) && p.second in frame.y..(frame.y + frame.height)
        for (index in 1 until points.size) {
            val a = points[index - 1]; val b = points[index]
            if (!inside(a) || inside(b)) continue
            val dx = b.first - a.first; val dy = b.second - a.second
            val tx = if (dx > 0) (frame.x + frame.width - a.first) / dx else if (dx < 0) (frame.x - a.first) / dx else Double.POSITIVE_INFINITY
            val ty = if (dy > 0) (frame.y + frame.height - a.second) / dy else if (dy < 0) (frame.y - a.second) / dy else Double.POSITIVE_INFINITY
            val t = minOf(tx, ty)
            val x = if (tx <= ty) if (dx > 0) frame.x + frame.width else frame.x else a.first + dx * t
            val y = if (ty <= tx) if (dy > 0) frame.y + frame.height else frame.y else a.second + dy * t
            return listOf(x to y) + points.drop(index)
        }
        return points
    }

    private fun crosses(a: Pair<Double, Double>, b: Pair<Double, Double>, box: Bounds): Boolean = crosses(a.first, a.second, b.first, b.second, box)

    private fun crosses(ax: Double, ay: Double, bx: Double, by: Double, box: Bounds): Boolean {
        if (ax == bx && ay == by) return ax > box.x && ax < box.x + box.width && ay > box.y && ay < box.y + box.height
        var lo = 0.0
        var hi = 1.0
        val dx = bx - ax
        if (abs(dx) < 1e-9) { if (!(ax > box.x && ax < box.x + box.width)) return false }
        else {
            val one = (box.x - ax) / dx
            val two = (box.x + box.width - ax) / dx
            lo = maxOf(lo, minOf(one, two)); hi = minOf(hi, maxOf(one, two))
            if (!(lo < hi - 1e-9)) return false
        }
        val dy = by - ay
        if (abs(dy) < 1e-9) { if (!(ay > box.y && ay < box.y + box.height)) return false }
        else {
            val one = (box.y - ay) / dy
            val two = (box.y + box.height - ay) / dy
            lo = maxOf(lo, minOf(one, two)); hi = minOf(hi, maxOf(one, two))
            if (!(lo < hi - 1e-9)) return false
        }
        return lo < 1.0 && hi > 0.0
    }

    private fun DoubleArray.above(value: Double): Int {
        var low = 0
        var high = size
        while (low < high) { val middle = (low + high) ushr 1; if (this[middle] > value) high = middle else low = middle + 1 }
        return low
    }

    private fun DoubleArray.reaching(value: Double): Int {
        var low = 0
        var high = size
        while (low < high) { val middle = (low + high) ushr 1; if (this[middle] >= value) high = middle else low = middle + 1 }
        return low
    }

    private class Frontier {
        private var cells = IntArray(256)
        private var scores = DoubleArray(256)
        var size = 0
            private set
        var score = 0.0
            private set

        fun push(cell: Int, value: Double) {
            if (size == cells.size) { cells = cells.copyOf(size * 2); scores = scores.copyOf(size * 2) }
            var child = size++
            while (child > 0) {
                val parent = (child - 1) / 2
                if (scores[parent] <= value) break
                cells[child] = cells[parent]; scores[child] = scores[parent]; child = parent
            }
            cells[child] = cell; scores[child] = value
        }

        fun pop(): Int {
            val first = cells[0]
            score = scores[0]
            size--
            if (size > 0) {
                val lastCell = cells[size]
                val lastScore = scores[size]
                var parent = 0
                while (parent * 2 + 1 < size) {
                    var child = parent * 2 + 1
                    if (child + 1 < size && scores[child + 1] < scores[child]) child++
                    if (lastScore <= scores[child]) break
                    cells[parent] = cells[child]; scores[parent] = scores[child]; parent = child
                }
                cells[parent] = lastCell; scores[parent] = lastScore
            }
            return first
        }
    }

    internal fun openRoute(from: Pair<Double, Double>, to: Pair<Double, Double>, boxes: List<Bounds>): List<Pair<Double, Double>> {
        if (from == to) return listOf(from)
        val margin = CardGap / 2
        val xs = (boxes.flatMap { listOf(it.x - margin, it.x + it.width + margin) } + listOf(from.first, to.first)).distinct().sorted()
        val ys = (boxes.flatMap { listOf(it.y - margin, it.y + it.height + margin) } + listOf(from.second, to.second)).distinct().sorted()
        val columns = xs.size
        val rows = ys.size
        val across = xs.toDoubleArray()
        val down = ys.toDoubleArray()
        val sideways = BooleanArray(columns * rows)
        val upright = BooleanArray(columns * rows)
        for (box in boxes) {
            val left = across.above(box.x)
            val right = across.reaching(box.x + box.width)
            val top = down.above(box.y)
            val bottom = down.reaching(box.y + box.height)
            for (y in top until bottom) for (x in maxOf(left - 1, 0) until minOf(right, columns - 1))
                if (!sideways[y * columns + x] && crosses(across[x], down[y], across[x + 1], down[y], box)) sideways[y * columns + x] = true
            for (x in left until right) for (y in maxOf(top - 1, 0) until minOf(bottom, rows - 1))
                if (!upright[y * columns + x] && crosses(across[x], down[y], across[x], down[y + 1], box)) upright[y * columns + x] = true
        }
        val start = ys.binarySearch(from.second) * columns + xs.binarySearch(from.first)
        val end = ys.binarySearch(to.second) * columns + xs.binarySearch(to.first)
        val (tx, ty) = to
        val costs = DoubleArray(columns * rows) { Double.POSITIVE_INFINITY }
        val prior = IntArray(costs.size) { -1 }
        val frontier = Frontier()
        fun relax(at: Int, neighbor: Int, ax: Double, ay: Double, bx: Double, by: Double, blocked: Boolean) {
            val cost = costs[at] + (abs(ax - bx) + abs(ay - by))
            if (cost >= costs[neighbor] || blocked) return
            costs[neighbor] = cost; prior[neighbor] = at; frontier.push(neighbor, cost + (abs(bx - tx) + abs(by - ty)))
        }
        costs[start] = 0.0; frontier.push(start, abs(from.first - tx) + abs(from.second - ty))
        while (frontier.size > 0) {
            val at = frontier.pop()
            val x = at % columns; val y = at / columns
            val ax = across[x]; val ay = down[y]
            if (frontier.score > costs[at] + (abs(ax - tx) + abs(ay - ty)) + 1e-6) continue
            if (at == end) break
            if (x > 0) relax(at, at - 1, ax, ay, across[x - 1], ay, sideways[y * columns + x - 1])
            if (x + 1 < columns) relax(at, at + 1, ax, ay, across[x + 1], ay, sideways[y * columns + x])
            if (y > 0) relax(at, at - columns, ax, ay, ax, down[y - 1], upright[(y - 1) * columns + x])
            if (y + 1 < rows) relax(at, at + columns, ax, ay, ax, down[y + 1], upright[y * columns + x])
        }
        require(costs[end].isFinite()) { "No local route avoids the fixed outside cards" }
        val path = generateSequence(end) { prior[it].takeIf { previous -> previous >= 0 } }.map { across[it % columns] to down[it / columns] }.toList().asReversed()
        return stitch(listOf(path))
    }

    fun rowsOf(node: BlueprintNode): Int = node.rows ?: maxOf(rowsUsed(node.inputs), rowsUsed(node.outputs))

    fun cardHeight(rows: Int): Double = HeaderHeight + rows * RowHeight + if (rows > 0) FooterHeight else 0.0

    fun cardHeight(node: BlueprintNode): Double {
        val rows = rowsOf(node)
        val height = node.pinHeader + rows * RowHeight + if (rows > 0) node.pinFooter else 0.0
        return node.body?.let { maxOf(height, node.pinHeader + it.height) } ?: height
    }

    fun cardWidth(node: BlueprintNode): Double = node.body?.let { maxOf(CardWidth, it.width) } ?: CardWidth

    fun pinY(row: Int, header: Double = HeaderHeight): Double = header + row * RowHeight + RowHeight / 2

    fun anchor(cards: Map<String, Card>, id: String, port: String?, provides: Boolean): Pair<Double, Double> =
        anchorIn(cards.getValue(id), port, provides, HeaderHeight / 2)

    fun bezier(from: Pair<Double, Double>, to: Pair<Double, Double>): List<Pair<Double, Double>> {
        val (sx, sy) = from
        val (ex, ey) = to
        val reach = maxOf(90.0, abs(ex - sx) * 0.45).let { if (ex < sx) it.coerceAtMost(320.0) else it }
        return PackedPoints(doubleArrayOf(sx, sy, sx + reach, sy, ex - reach, ey, ex, ey))
    }

    fun sample(bezier: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val (sx, sy) = bezier[0]
        val (ax, ay) = bezier[1]
        val (bx, by) = bezier[2]
        val (ex, ey) = bezier[3]
        val coordinates = DoubleArray(50)
        (0..24).forEach { step ->
            val t = step / 24.0
            val u = 1 - t
            coordinates[step * 2] = u * u * u * sx + 3 * u * u * t * ax + 3 * u * t * t * bx + t * t * t * ex
            coordinates[step * 2 + 1] = u * u * u * sy + 3 * u * u * t * ay + 3 * u * t * t * by + t * t * t * ey
        }
        return PackedPoints(coordinates)
    }

    fun curve(from: Pair<Double, Double>, to: Pair<Double, Double>): List<Pair<Double, Double>> = sample(bezier(from, to))

    fun balancedLanes(
        heights: List<Double>,
        aspect: Double = 1.4,
        columnWidth: Double = CardWidth,
        columnGap: Double = LayerGap,
    ): List<Int> {
        if (heights.isEmpty()) return emptyList()
        val tall = heights.map { ceil(it) + CardGap }
        val total = tall.sum()
        val widthUnit = maxOf(columnWidth, 1.0)
        var best = List(heights.size) { 0 }
        var score = Double.POSITIVE_INFINITY
        for (columns in 1..tall.size) {
            var low = tall.max()
            var high = total
            while (low < high) {
                val middle = floor((low + high) / 2)
                if (columnsWithin(tall, middle).last() < columns) high = middle else low = middle + 1
            }
            val lanes = columnsWithin(tall, low)
            val filled = DoubleArray(lanes.last() + 1)
            lanes.forEachIndexed { index, lane -> filled[lane] += tall[index] }
            val width = filled.size * widthUnit + (filled.size - 1) * columnGap
            val next = abs(ln(width / maxOf(filled.max() - CardGap, 1.0) / aspect))
            if (next < score - 1e-9) {
                score = next
                best = lanes
            }
        }
        return best
    }

    private fun columnsWithin(tall: List<Double>, limit: Double): List<Int> {
        var lane = 0
        var filled = 0.0
        var count = 0
        return tall.map { height ->
            if (filled > 0 && (filled + height > limit || count == WrapAt)) {
                lane += 1
                filled = 0.0
                count = 0
            }
            filled += height
            count += 1
            lane
        }
    }

    private fun rowsUsed(specs: List<PinSpec>): Int = specs.withIndex().maxOfOrNull { (index, spec) -> (spec.row ?: index) + 1 } ?: 0

    internal fun pinsOf(node: BlueprintNode): List<Pin> =
        node.inputs.mapIndexed { index, spec -> Pin(spec.key, spec.type, false, pinY(spec.row ?: index, node.pinHeader), spec.wiring) } +
            node.outputs.mapIndexed { index, spec -> Pin(spec.key, spec.type, true, pinY(spec.row ?: index, node.pinHeader), spec.wiring) }

    internal fun anchorIn(box: Bounds, port: String?, provides: Boolean, middle: Double): Pair<Double, Double> {
        val pin = port?.let { name -> (box as? Card)?.pins?.firstOrNull { it.provides == provides && it.key == name } }
        return (if (provides) box.x + box.width else box.x) to box.y + (pin?.y ?: middle)
    }

    internal fun translate(points: List<Pair<Double, Double>>, dx: Double, dy: Double) = transformPoints(points, { it + dx }, { it + dy })

    internal fun packed(flat: DoubleArray, reversed: Boolean): List<Pair<Double, Double>> {
        if (!reversed) return PackedPoints(flat)
        val count = flat.size / 2
        return PackedPoints(DoubleArray(count * 2) { at -> flat[(count - 1 - at / 2) * 2 + at % 2] })
    }

    internal fun join(edges: List<BlueprintEdge>, ends: Map<String, List<Pin>>, bundles: Boolean = true): List<FrameEdge> {
        val joined = LinkedHashMap<String, Pair<FrameEdge, MutableList<String>>>()
        edges.forEach { edge ->
            val fromPins = ends[edge.from]
            val toPins = ends[edge.to]
            if (fromPins == null || toPins == null) return@forEach
            val fromPort = edge.fromPort?.takeIf { key -> fromPins.any { it.provides && it.key == key } }
            val toPort = edge.toPort?.takeIf { key -> toPins.any { !it.provides && it.key == key } }
            val id = encodeKey(
                listOf(edge.kind.name, edge.from, fromPort, edge.to, toPort, edge.family, edge.reversed.toString(), edge.curved.toString()) +
                    if (bundles) emptyList() else listOf(edge.id),
            )
            joined.getOrPut(id) { FrameEdge(id, edge.from, edge.to, fromPort, toPort, edge.kind, edge.reversed, emptyList(), edge.family, edge.curved) to ArrayList() }.second += edge.id
        }
        val perPort = joined.values.map { (edge, members) -> edge.copy(members = members) }
        if (!bundles) return perPort
        val byPair = LinkedHashMap<EdgePairKey, MutableList<FrameEdge>>()
        perPort.forEach { edge ->
            byPair.getOrPut(EdgePairKey(edge.kind, edge.from, edge.to, edge.reversed, edge.curved)) { ArrayList() } += edge
        }
        val collapsed = ArrayList<FrameEdge>(perPort.size)
        byPair.forEach { (key, group) ->
            if (group.size > ParallelBundleThreshold && group.any { it.fromPort != null || it.toPort != null }) {
                val family = group.firstOrNull { it.family.isNotBlank() }?.family ?: group.first().family
                val id = encodeKey(
                    listOf(key.kind.name, key.from, null, key.to, null, family, key.reversed.toString(), key.curved.toString(), "trunk"),
                )
                collapsed += FrameEdge(
                    id = id,
                    from = key.from,
                    to = key.to,
                    fromPort = null,
                    toPort = null,
                    kind = key.kind,
                    reversed = key.reversed,
                    members = group.flatMap { it.members },
                    family = family,
                    curved = key.curved,
                )
            } else {
                collapsed += group
            }
        }
        return collapsed
    }

    internal fun hintPairs(curved: List<FrameEdge>, routed: List<FrameEdge>, minimum: Int): List<Pair<String, String>> {
        val linked = routed.flatMapTo(HashSet()) { listOf(it.from to it.to, it.to to it.from) }
        class Tally(val low: String, val high: String) { var forward = 0; var backward = 0 }
        val pairs = LinkedHashMap<Pair<String, String>, Tally>()
        curved.forEach { edge ->
            val forward = edge.from < edge.to
            val low = if (forward) edge.from else edge.to
            val high = if (forward) edge.to else edge.from
            val tally = pairs.getOrPut(low to high) { Tally(low, high) }
            if (forward) tally.forward += edge.members.size else tally.backward += edge.members.size
        }
        return pairs.filter { (key, tally) -> tally.forward + tally.backward >= minimum && key !in linked }
            .map { (_, tally) -> if (tally.forward >= tally.backward) tally.low to tally.high else tally.high to tally.low }
    }

    internal class Wrapped(val layout: FrameLayout, val moved: Set<String> = emptySet(), val shift: (Double) -> Double = { it })

    internal fun wrapLayers(flat: FrameLayout, framed: Set<String>, gap: Double = CardGap): Wrapped {
        if (flat.cards.isEmpty()) return Wrapped(flat)
        val layers = ArrayList<MutableList<Card>>()
        var reach = Double.NEGATIVE_INFINITY
        flat.cards.values.sortedBy { it.x }.forEach { card ->
            if (layers.isEmpty() || card.x >= reach) layers += mutableListOf(card)
            else layers.last() += card
            reach = maxOf(reach, card.x + card.width)
        }
        if (layers.none { it.size > WrapAt }) return Wrapped(flat)
        val cards = LinkedHashMap(flat.cards)
        val moved = hashSetOf<String>()
        val shifts = mutableListOf<Pair<Double, Double>>()
        var shifted = 0.0
        layers.forEach { layer ->
            val layerLeft = layer.minOf { it.x }
            val right = layer.maxOf { it.x + it.width }
            val span = right - layerLeft
            val maxCardWidth = layer.maxOf { it.width }
            if (shifted != 0.0) layer.forEach { card -> cards[card.id] = card.copy(x = card.x + shifted) }
            if (layer.size <= WrapAt) return@forEach
            val ordered = layer.sortedBy { it.y }
            val lanes = balancedLanes(ordered.map { it.height }, columnWidth = maxCardWidth, columnGap = ColumnGap)
            val columns = lanes.last() + 1
            val top = ordered.first().y
            val stacks = ordered.withIndex().groupBy { lanes[it.index] }
            var columnX = layerLeft + shifted
            var wrappedRight = columnX
            for (column in 0 until columns) {
                val stack = stacks[column].orEmpty()
                if (stack.isEmpty()) continue
                val colWidth = stack.maxOf { it.value.width }
                var y = top
                stack.forEach { (_, card) ->
                    cards[card.id] = card.copy(x = columnX, y = y)
                    moved += card.id
                    y += card.height + gap
                }
                wrappedRight = maxOf(wrappedRight, columnX + colWidth)
                columnX += colWidth + ColumnGap
            }
            val widened = ((wrappedRight - (layerLeft + shifted)) - span).coerceAtLeast(0.0)
            shifts += right to widened
            shifted += widened
        }
        fun shift(x: Double) = x + shifts.filter { (from, _) -> x >= from }.sumOf { it.second }
        fun anchor(id: String, port: String?, provides: Boolean) = anchorIn(cards.getValue(id), port, provides, if (id in framed) FrameTop / 2 else HeaderHeight / 2)
        val links = flat.links.map { link ->
            if (link.from in moved || link.to in moved) link.copy(points = bezier(anchor(link.from, link.fromPort, true), anchor(link.to, link.toPort, false)), curve = true)
            else link.copy(points = transformPoints(link.points, ::shift) { it })
        }
        val right = flat.width - flat.cards.values.maxOf { it.x + it.width }
        val bottom = flat.height - flat.cards.values.maxOf { it.y + it.height }
        return Wrapped(FrameLayout(cards, links, cards.values.maxOf { it.x + it.width } + right, cards.values.maxOf { it.y + it.height } + bottom, flat.frames, flat.failure), moved, ::shift)
    }

    internal fun shifted(points: List<Pair<Double, Double>>, shift: (Double) -> Double) = transformPoints(points, shift) { it }

    internal fun gather(request: FrameRequest, result: FrameResult): FrameResult {
        val boxes = request.graph.boxes
        if (request.doors.isEmpty() || result.nodes.size < boxes.size * 2) return result
        val owner = HashMap<String, Int>(boxes.size * 4)
        boxes.forEachIndexed { at, box -> box.pins.forEach { owner[it.id] = at } }
        val joined = IntArray(boxes.size) { it }
        fun root(v: Int): Int { var r = v; while (joined[r] != r) r = joined[r]; return r }
        val sources = request.graph.lines.map { owner[it.source] }
        request.graph.lines.forEachIndexed { at, line ->
            val a = sources[at] ?: return@forEachIndexed
            val b = owner[line.target] ?: return@forEachIndexed
            val ra = root(a); val rb = root(b)
            if (ra != rb) joined[maxOf(ra, rb)] = minOf(ra, rb)
        }
        val anchored = request.doors.mapTo(HashSet()) { root(it.box) }
        val held = BooleanArray(boxes.size) { root(it) in anchored }
        val drawn = BooleanArray(result.edges.size) { it < request.routed.size }.also { shown -> request.passes.forEach { if (it.line < shown.size) shown[it.line] = true } }
        fun tied(at: Int) = sources.getOrNull(at)?.let { held[it] } == true
        fun marks(axis: Int) = boxes.indices.filter { held[it] }.map { doubleArrayOf(result.nodes[it * 2 + axis], result.nodes[it * 2 + axis] + if (axis == 0) boxes[it].width else boxes[it].height) } +
            result.edges.indices.filter { drawn[it] && tied(it) }.flatMap { at -> result.edges[at].let { flat -> (axis until flat.size step 2).map { doubleArrayOf(flat[it], flat[it]) } } }
        val across = Squeeze(marks(0), LayerGap)
        val down = Squeeze(marks(1), LooseGap)
        val settled = DoubleArray(result.nodes.size) { at -> if (at / 2 < boxes.size && held[at / 2]) (if (at % 2 == 0) across else down).at(result.nodes[at]) else result.nodes[at] }
        val traced = result.edges.mapIndexed { at, flat -> if (tied(at)) DoubleArray(flat.size) { (if (it % 2 == 0) across else down).at(flat[it]) } else flat }
        fun x(at: Int) = settled[at * 2]
        fun y(at: Int) = settled[at * 2 + 1]
        var edgeRight = boxes.indices.maxOf { result.nodes[it * 2] + boxes[it].width }
        var edgeBottom = boxes.indices.maxOf { result.nodes[it * 2 + 1] + boxes[it].height }
        result.edges.forEachIndexed { at, flat -> if (sources.getOrNull(at) != null) for (point in flat.indices step 2) { edgeRight = maxOf(edgeRight, flat[point]); edgeBottom = maxOf(edgeBottom, flat[point + 1]) } }
        val padRight = (result.width - edgeRight).coerceAtLeast(0.0)
        val padBottom = (result.height - edgeBottom).coerceAtLeast(0.0)
        val outlines = HashMap<Int, DoubleArray>()
        fun include(component: Int, px: Double, py: Double) {
            val box = outlines.getOrPut(component) { doubleArrayOf(px, py, px, py) }
            box[0] = minOf(box[0], px); box[1] = minOf(box[1], py)
            box[2] = maxOf(box[2], px); box[3] = maxOf(box[3], py)
        }
        boxes.indices.forEach { at ->
            val component = root(at)
            include(component, x(at), y(at))
            include(component, x(at) + boxes[at].width, y(at) + boxes[at].height)
        }
        traced.forEachIndexed { at, edge ->
            val component = sources.getOrNull(at)?.let(::root) ?: return@forEachIndexed
            for (point in edge.indices step 2) include(component, edge[point], edge[point + 1])
        }
        val left = outlines.values.minOf { it[0] }
        val top = outlines.values.minOf { it[1] }
        val coreBounds = outlines.filterKeys { it in anchored }.values
        val coreLeft = coreBounds.minOf { it[0] }
        val coreTop = coreBounds.minOf { it[1] }
        val coreWidth = coreBounds.maxOf { it[2] } - coreLeft
        val coreHeight = coreBounds.maxOf { it[3] } - coreTop
        val pieces = boxes.indices.groupBy(::root).filterKeys { it !in anchored }.values.sortedByDescending { it.size }
        val bounds = pieces.map { outlines.getValue(root(it.first())) }
        val sizes = bounds.map { (it[2] - it[0]) to (it[3] - it[1]) }
        val area = sizes.sumOf { (wide, tall) -> (wide + LooseGap) * (tall + LooseGap) }
        val corridors = request.doors.filter { it.exit }.map { y(it.box) + DoorSize / 2 - coreTop }.sorted()
        class Shelved(beside: Boolean, spread: Double) {
            val spots: List<Pair<Double, Double>>
            val width: Double
            val height: Double
            init {
                val shelved = Layered.shelves(sizes, LooseGap, spread)
                val lowered = HashMap<Double, Double>()
                var pushed = 0.0
                if (beside) shelved.map { it.second }.distinct().sorted().forEach { shelf ->
                    val tall = sizes.indices.filter { shelved[it].second == shelf }.maxOf { sizes[it].second }
                    var at = shelf + pushed
                    corridors.forEach { corridor -> if (at < corridor + LooseGap / 2 && at + tall > corridor - LooseGap / 2) at = corridor + LooseGap / 2 }
                    pushed = at - shelf
                    lowered[shelf] = pushed
                }
                spots = shelved.map { (px, py) -> if (beside) coreWidth + LooseGap + px to py + (lowered[py] ?: 0.0) else px to coreHeight + LooseGap + py }
                width = maxOf(coreWidth, sizes.indices.maxOfOrNull { spots[it].first + sizes[it].first } ?: 0.0)
                height = maxOf(coreHeight, sizes.indices.maxOfOrNull { spots[it].second + sizes[it].second } ?: 0.0)
            }
            private val shape = width / height.coerceAtLeast(1.0)
            val proportioned = shape in LooseNarrow..LooseWide
            val cost = width * height * (1 + abs(ln(shape / LooseShape)))
        }
        val shelved = if (pieces.isEmpty()) null else listOf(true, false).flatMap { beside ->
            val breadth = (if (beside) coreHeight else coreWidth).coerceAtLeast(1.0)
            val natural = (if (beside) area / (breadth * breadth) else breadth * breadth / area).coerceIn(1 / LooseSpread, LooseSpread)
            (generateSequence(1 / LooseSpread) { it * 2 }.takeWhile { it <= LooseSpread } + natural).distinct().map { Shelved(beside, it) }.toList()
        }.let { shapes -> shapes.filter { it.proportioned }.ifEmpty { shapes }.minBy { it.cost } }
        val dx = DoubleArray(boxes.size)
        val dy = DoubleArray(boxes.size)
        boxes.indices.forEach { if (held[it]) { dx[it] = left - coreLeft; dy[it] = top - coreTop } }
        pieces.forEachIndexed { at, piece -> piece.forEach {
            dx[it] = left + shelved!!.spots[at].first - bounds[at][0]
            dy[it] = top + shelved.spots[at].second - bounds[at][1]
        } }
        val nodes = DoubleArray(settled.size) { settled[it] + if (it / 2 < boxes.size) (if (it % 2 == 0) dx[it / 2] else dy[it / 2]) else 0.0 }
        val edges = traced.mapIndexed { at, flat -> val box = sources.getOrNull(at) ?: return@mapIndexed flat; DoubleArray(flat.size) { flat[it] + if (it % 2 == 0) dx[box] else dy[box] } }
        var right = boxes.indices.maxOf { nodes[it * 2] + boxes[it].width }
        var bottom = boxes.indices.maxOf { nodes[it * 2 + 1] + boxes[it].height }
        edges.forEachIndexed { at, flat -> if (sources.getOrNull(at) != null) for (point in flat.indices step 2) { right = maxOf(right, flat[point]); bottom = maxOf(bottom, flat[point + 1]) } }
        return FrameResult(right + padRight, bottom + padBottom, nodes, edges, result.failure)
    }

    private class Squeeze(spans: List<DoubleArray>, limit: Double) {
        private val starts: DoubleArray
        private val shifts: DoubleArray

        init {
            val merged = ArrayList<DoubleArray>()
            spans.sortedBy { it[0] }.forEach { span ->
                val last = merged.lastOrNull()
                if (last != null && span[0] <= last[1] + limit) last[1] = maxOf(last[1], span[1]) else merged += doubleArrayOf(span[0], span[1])
            }
            starts = DoubleArray(merged.size) { merged[it][0] }
            shifts = DoubleArray(merged.size)
            for (at in 1 until merged.size) shifts[at] = shifts[at - 1] + merged[at][0] - merged[at - 1][1] - limit
        }

        fun at(value: Double): Double = if (starts.isEmpty()) value else value - shifts[(starts.above(value) - 1).coerceAtLeast(0)]
    }

    private const val LooseGap = 36.0
    private const val LooseSpread = 8.0
    private const val LooseShape = 1.6
    private const val LooseNarrow = 2.0 / 3.0
    private const val LooseWide = 4.0

    internal fun stitch(pieces: List<List<Pair<Double, Double>>>): List<Pair<Double, Double>> {
        val points = ArrayList<Pair<Double, Double>>(pieces.sumOf { it.size })
        fun add(point: Pair<Double, Double>) {
            if (points.isNotEmpty() && abs(points.last().first - point.first) < 1e-6 && abs(points.last().second - point.second) < 1e-6) return
            if (points.size >= 2) {
                val a = points[points.size - 2]; val b = points.last()
                if ((abs(a.first - b.first) < 1e-6 && abs(b.first - point.first) < 1e-6) || (abs(a.second - b.second) < 1e-6 && abs(b.second - point.second) < 1e-6)) { points[points.size - 1] = point; return }
            }
            points += point
        }
        pieces.forEach { piece -> piece.forEach(::add) }
        return points
    }

    internal fun pinned(points: List<Pair<Double, Double>>, point: Pair<Double, Double>, atEnd: Boolean): List<Pair<Double, Double>> {
        if (points.size < 2) return points
        val tip = if (atEnd) points.size - 1 else 0
        val near = if (atEnd) points.size - 2 else 1
        if (abs(points[tip].first - point.first) > 2.0 || abs(points[tip].second - point.second) > 2.0) return points
        val moved = points.toMutableList()
        if (points.size > 2 && abs(points[near].second - points[tip].second) < 1e-6) moved[near] = points[near].first to point.second
        moved[tip] = point
        return moved
    }

    internal fun fill(blocks: List<Block>, aspect: Double): List<Pair<Block, Pair<Double, Double>>> {
        if (blocks.isEmpty()) return emptyList()
        val ordered = blocks.sortedByDescending { it.width * it.height }
        val area = ordered.sumOf { (it.width + GroupGap) * (it.height + GroupGap) }
        val at = Layered.skyline(ordered.map { it.width to it.height }, GroupGap, sqrt(area * aspect))
        return ordered.indices.map { ordered[it] to at[it] }
    }

    internal fun pack(blocks: List<Block>, aspect: Double): List<Pair<Block, Pair<Double, Double>>> {
        val (loose, own) = blocks.partition { it.group.loose }
        fun shelves(group: List<Block>, limit: Double): List<List<Block>> = group.fold(mutableListOf<MutableList<Block>>()) { rows, block ->
            rows.firstOrNull { row -> row.sumOf { it.width } + GroupGap * row.size + block.width <= limit }?.add(block) ?: rows.add(mutableListOf(block))
            rows
        }
        fun rows(limit: Double) = shelves(own, limit) + shelves(loose, limit)
        fun width(rows: List<List<Block>>) = rows.maxOfOrNull { row -> row.sumOf { it.width } + GroupGap * (row.size - 1) } ?: 0.0
        fun height(rows: List<List<Block>>) = rows.sumOf { row -> row.maxOf { it.height } } + GroupGap * (rows.size - 1).coerceAtLeast(0)
        fun span(group: List<Block>) = group.sumOf { it.width } + GroupGap * (group.size - 1).coerceAtLeast(0)
        val widest = blocks.maxOfOrNull { it.width } ?: 0.0
        val longest = maxOf(span(own), span(loose))
        val chosen = (0..60).map { widest + (longest - widest) * it / 60.0 }.distinct().map(::rows).minByOrNull { rows ->
            abs(ln(width(rows) / height(rows).coerceAtLeast(1.0) / aspect)) + 0.015 * rows.size
        }.orEmpty()
        val placed = mutableListOf<Pair<Block, Pair<Double, Double>>>()
        var y = 0.0
        chosen.forEach { row ->
            var x = 0.0
            row.forEach { block ->
                placed += block to (x to y)
                x += block.width + GroupGap
            }
            y += row.maxOf { it.height } + GroupGap
        }
        return placed
    }
}

internal val BlueprintNode.inner: BlueprintGroup? get() = group

class BlueprintPlan(val groups: List<BlueprintGroup>, edges: List<BlueprintEdge>, val options: LayoutOptions = LayoutOptions()) {
    private val pins = HashMap<String, List<Pin>>()
    private val groupOf = HashMap<String, String>()
    private val rootOf = HashMap<String, String>()
    private val parentOf = HashMap<String, String>()
    private val frames = LinkedHashMap<String, BlueprintGroup>()
    private val inside = HashMap<String, MutableList<FrameEdge>>()
    private val hinted = HashMap<String, MutableList<FrameEdge>>()
    private val leaving = HashMap<String, LinkedHashMap<String, MutableList<FrameEdge>>>()
    private val arriving = HashMap<String, LinkedHashMap<String, MutableList<FrameEdge>>>()
    private val joined: List<FrameEdge>
    private val overlays: Set<String>
    val stages: List<List<String>>

    init {
        val depth = HashMap<String, Int>()
        val nested = ArrayList<String>()
        fun walk(group: BlueprintGroup, root: String): Int {
            frames[group.key] = group
            var deepest = -1
            group.nodes.forEach { node ->
                groupOf[node.id] = group.key
                rootOf[node.id] = root
                val inner = node.inner
                if (inner == null) pins[node.id] = BlueprintEngine.pinsOf(node)
                else {
                    parentOf[node.id] = group.key
                    nested += node.id
                    deepest = maxOf(deepest, walk(inner, root))
                }
            }
            depth[group.key] = deepest + 1
            return deepest + 1
        }
        groups.forEach { walk(it, it.key) }
        val merged = BlueprintEngine.join(edges, pins + nested.associateWith { emptyList() }, options.bundles)
        fun crosses(edge: FrameEdge) = rootOf[edge.from] != rootOf[edge.to]
        overlays = if (merged.none { it.kind == LinkKind.Wire && crosses(it) }) emptySet()
            else merged.filter { it.kind == LinkKind.Route && crosses(it) }.mapTo(HashSet()) { it.id }
        joined = merged.map { edge -> if (edge.id in overlays) edge.copy(curved = true) else edge }
        fun chain(id: String) = generateSequence(groupOf[id]) { parentOf[it] }
        joined.forEach { edge ->
            val source = rootOf[edge.from] ?: return@forEach
            val target = rootOf[edge.to] ?: return@forEach
            val above = chain(edge.to).toSet()
            val common = chain(edge.from).firstOrNull { it in above }
            if (!edge.curved) {
                common?.let { inside.getOrPut(it) { ArrayList() } += edge }
                val into = common?.let { memberIn(it, edge.to) } ?: target
                val out = common?.let { memberIn(it, edge.from) } ?: source
                chain(edge.from).takeWhile { it != common }.forEach { leaving.getOrPut(it) { LinkedHashMap() }.getOrPut(if (options.bundles) into else edge.id) { ArrayList() } += edge }
                chain(edge.to).takeWhile { it != common }.forEach { arriving.getOrPut(it) { LinkedHashMap() }.getOrPut(if (options.bundles) out else edge.id) { ArrayList() } += edge }
            } else if (common != null) {
                val from = memberIn(common, edge.from)
                val to = memberIn(common, edge.to)
                if (from != null && to != null && from != to) hinted.getOrPut(common) { ArrayList() } += edge.copy(from = from, to = to)
            }
        }
        val laid = frames.values
        val top = laid.maxOfOrNull { depth[it.key] ?: 0 } ?: 0
        stages = (0..top).map { stage -> laid.filter { depth[it.key] == stage }.map { it.key } }.filter { it.isNotEmpty() }
    }

    private fun memberIn(group: String, id: String): String? {
        var cursor: String? = id
        while (cursor != null) {
            val holder = groupOf[cursor]
            if (holder == group) return cursor
            cursor = holder?.takeIf { it in parentOf }
        }
        return null
    }

    inline fun laid(lay: (List<FrameRequest>) -> List<FrameResult>): Map<String, FrameLayout> {
        val flats = LinkedHashMap<String, FrameLayout>()
        stages.forEach { stage ->
            val requests = stage.map { request(it, flats) }
            lay(requests).forEachIndexed { index, result -> flats[requests[index].key] = read(requests[index], result, flats) }
        }
        return flats
    }

    fun request(key: String, flats: Map<String, FrameLayout>): FrameRequest {
        val group = frames.getValue(key)
        val routed = inside[key].orEmpty().filter { !it.curved }
        val hints = BlueprintEngine.hintPairs(hinted[key].orEmpty(), routed, options.hints)
        val indexOf = HashMap<String, Int>(group.nodes.size * 2).also { map -> group.nodes.forEachIndexed { index, node -> map[node.id] = index } }
        val used = Array(group.nodes.size) { HashSet<String>() }
        fun port(id: String, port: String?, provides: Boolean): String {
            val index = indexOf.getValue(id)
            val pin = if (port == null) -1 else pins[id].orEmpty().indexOfFirst { it.provides == provides && it.key == port }
            return "n$index${if (provides) "e" else "w"}${if (pin >= 0) pin.toString() else ""}".also { used[index] += it }
        }
        fun doorway(member: String, root: String, exit: Boolean): String {
            val index = indexOf.getValue(member)
            val inner = flats[member]
            val keys = (if (exit) inner?.exits else inner?.entries)?.keys?.toList().orEmpty()
            return "n$index${if (exit) "o" else "i"}${keys.indexOf(root)}".also { used[index] += it }
        }
        val first = group.nodes.minOfOrNull { it.lane }
        val last = group.nodes.maxOfOrNull { it.lane }
        val ends = group.mode == Lanes.Ends
        val flipped = HashSet<Int>()
        val incoming = HashSet<Int>()
        val outgoing = HashSet<Int>()
        fun line(at: Int, from: String, fromPort: String?, to: String, toPort: String?, identity: String? = null): ElkLine {
            val sourceMember = checkNotNull(memberIn(key, from))
            val targetMember = checkNotNull(memberIn(key, to))
            val source = if (sourceMember == from) port(from, fromPort, true) else doorway(sourceMember, if (options.bundles || identity == null) targetMember else identity, true)
            val target = if (targetMember == to) port(to, toPort, false) else doorway(targetMember, if (options.bundles || identity == null) sourceMember else identity, false)
            val back = ends && group.nodes[indexOf.getValue(sourceMember)].lane > group.nodes[indexOf.getValue(targetMember)].lane
            if (back) flipped += at
            outgoing += indexOf.getValue(if (back) targetMember else sourceMember)
            incoming += indexOf.getValue(if (back) sourceMember else targetMember)
            return if (back) ElkLine("e$at", target, source) else ElkLine("e$at", source, target)
        }
        val lines = ArrayList<ElkLine>()
        routed.forEachIndexed { at, edge -> lines += line(at, edge.from, edge.fromPort, edge.to, edge.toPort, edge.id) }
        hints.forEachIndexed { at, (from, to) -> lines += line(routed.size + at, from, null, to, null) }
        val doors = ArrayList<FrameDoor>()
        val passes = ArrayList<FramePass>()
        val gates = ArrayList<ElkBox>()
        fun open(root: String, exit: Boolean, edges: List<FrameEdge>) {
            val name = "d${doors.size}"
            val pin = name + if (exit) "w" else "e"
            val partitioned = group.mode == Lanes.Ranks || group.mode == Lanes.Columns
            doors += FrameDoor(root, exit, group.nodes.size + doors.size)
            gates += ElkBox(name, BlueprintEngine.DoorSize, BlueprintEngine.DoorSize, listOf(ElkPin(pin, if (exit) -1.0 else BlueprintEngine.DoorSize, BlueprintEngine.DoorSize / 2, !exit)),
                linkedMapOf("elk.portConstraints" to "FIXED_POS", "elk.layered.layering.layerConstraint" to
                    (if (exit) "LAST" else "FIRST") + if (partitioned) "" else "_SEPARATE").apply {
                    if (partitioned) this["elk.partitioning.partition"] =
                        (if (exit) (last ?: 0) + 1 else (first ?: 0) - 1).toString()
                })
            val grouped = LinkedHashMap<Triple<String, String?, Boolean>, MutableList<String>>()
            edges.forEach { edge ->
                val end = if (exit) edge.from else edge.to
                val member = memberIn(key, end) ?: return@forEach
                val inner = member != end
                grouped.getOrPut(Triple(member, if (inner) null else if (exit) edge.fromPort else edge.toPort, inner)) { ArrayList() } += edge.id
            }
            grouped.forEach { (at, ids) ->
                val (member, pinKey, inner) = at
                val end = if (inner) doorway(member, root, exit) else port(member, pinKey, exit)
                passes += FramePass(lines.size, doors.size - 1, member, pinKey, inner, ids)
                lines += if (exit) ElkLine("p${lines.size}", end, pin) else ElkLine("p${lines.size}", pin, end)
            }
        }
        arriving[key]?.forEach { (root, edges) -> open(root, false, edges) }
        leaving[key]?.forEach { (root, edges) -> open(root, true, edges) }
        val columns = if (group.mode == Lanes.Ranks) group.nodes.map { it.lane } else null
        val boxes = group.nodes.mapIndexed { index, node ->
            val framed = node.inner != null
            val flat = flats[node.id]
            val width = if (framed) (flat?.width ?: 0.0) + 2 * BlueprintEngine.FrameSide else BlueprintEngine.cardWidth(node)
            val height = if (framed) (flat?.height ?: 0.0) + BlueprintEngine.FrameTop + BlueprintEngine.FrameSide else BlueprintEngine.cardHeight(node)
            val middle = if (framed) BlueprintEngine.FrameTop / 2 else BlueprintEngine.HeaderHeight / 2
            val ports = ArrayList<ElkPin>()
            fun wanted(name: String) = options.ports == Ports.All || name in used[index]
            pins[node.id].orEmpty().forEachIndexed { at, pin ->
                val name = "n$index${if (pin.provides) "e" else "w"}$at"
                if (wanted(name)) ports += ElkPin(name, if (pin.provides) width else -1.0, pin.y, pin.provides)
            }
            if (wanted("n${index}w")) ports += ElkPin("n${index}w", -1.0, middle, false)
            if (wanted("n${index}e")) ports += ElkPin("n${index}e", width, middle, true)
            flat?.entries?.values?.forEachIndexed { at, (_, y) -> if (wanted("n${index}i$at")) ports += ElkPin("n${index}i$at", -1.0, BlueprintEngine.FrameTop + y, false) }
            flat?.exits?.values?.forEachIndexed { at, (_, y) -> if (wanted("n${index}o$at")) ports += ElkPin("n${index}o$at", width, BlueprintEngine.FrameTop + y, true) }
            val settings = linkedMapOf("elk.portConstraints" to "FIXED_POS")
            if (group.mode == Lanes.Columns) settings["elk.partitioning.partition"] = node.lane.toString()
            columns?.let { settings["elk.partitioning.partition"] = it[index].toString() }
            if (ends && first != last) when {
                node.lane == first && index !in incoming -> settings["elk.layered.layering.layerConstraint"] = "FIRST"
                node.lane == last && index !in outgoing -> settings["elk.layered.layering.layerConstraint"] = "LAST"
            }
            ElkBox("n$index", width, height, ports, settings)
        }
        val graph = linkedMapOf(
            "elk.algorithm" to "layered",
            "elk.direction" to "RIGHT",
            "elk.edgeRouting" to "ORTHOGONAL",
            "elk.spacing.nodeNode" to options.gaps.card.option(),
            "elk.layered.spacing.nodeNodeBetweenLayers" to options.gaps.layer.option(),
            "elk.layered.spacing.edgeNodeBetweenLayers" to "16",
            "elk.layered.spacing.edgeEdgeBetweenLayers" to "7",
            "elk.spacing.edgeEdge" to "7",
            "elk.spacing.edgeNode" to "12",
            "elk.randomSeed" to "7",
            "elk.partitioning.activate" to (group.mode == Lanes.Columns || columns != null).toString(),
            "elk.hierarchyHandling" to "SEPARATE_CHILDREN",
        )
        if (options.ordered) {
            graph["elk.layered.considerModelOrder.strategy"] = "NODES_AND_EDGES"
            graph["elk.layered.cycleBreaking.strategy"] = "GREEDY_MODEL_ORDER"
        }
        if (group.loose) graph["elk.aspectRatio"] = "1.4"
        if (group.wrap) graph[LayeredFrameLayouter.Wrap] = "true"
        if (doors.isNotEmpty()) graph["elk.separateConnectedComponents"] = "false"
        return FrameRequest(key, group, ElkGraph(graph, boxes + gates, lines), routed, flipped, doors, passes)
    }

    fun read(request: FrameRequest, laid: FrameResult, flats: Map<String, FrameLayout>): FrameLayout {
        val result = BlueprintEngine.gather(request, laid)
        val group = request.group
        val framed = HashSet<String>()
        val items = LinkedHashMap<String, Card>(group.nodes.size * 2)
        group.nodes.forEachIndexed { index, node ->
            val x = result.nodes.getOrElse(index * 2) { 0.0 }
            val y = result.nodes.getOrElse(index * 2 + 1) { 0.0 }
            items[node.id] = if (node.inner == null) Card(node.id, x, y, BlueprintEngine.cardWidth(node), BlueprintEngine.cardHeight(node), pins[node.id].orEmpty(), node.folded, node.lane, node.pinHeader)
            else {
                framed += node.id
                val flat = flats[node.id]
                Card(node.id, x, y, (flat?.width ?: 0.0) + 2 * BlueprintEngine.FrameSide, (flat?.height ?: 0.0) + BlueprintEngine.FrameTop + BlueprintEngine.FrameSide, emptyList(), 0, node.lane)
            }
        }
        fun end(id: String, other: String, port: String?, provides: Boolean, identity: String): Pair<Double, Double> {
            val member = checkNotNull(memberIn(group.key, id))
            val box = items.getValue(member)
            if (member == id) return BlueprintEngine.anchorIn(box, port, provides, if (member in framed) BlueprintEngine.FrameTop / 2 else BlueprintEngine.HeaderHeight / 2)
            val child = flats.getValue(member)
            val neighbor = checkNotNull(memberIn(group.key, other))
            val at = (if (provides) child.exits else child.entries).getValue(if (options.bundles) neighbor else identity)
            return (if (provides) box.x + box.width else box.x) to box.y + BlueprintEngine.FrameTop + at.second
        }
        val links = request.routed.mapIndexed { index, edge ->
            val raw = BlueprintEngine.packed(result.edges.getOrNull(index) ?: DoubleArray(0), index in request.flipped)
            val points = BlueprintEngine.pinned(BlueprintEngine.pinned(raw, end(edge.from, edge.to, edge.fromPort, true, edge.id), false), end(edge.to, edge.from, edge.toPort, false, edge.id), true)
            Link(edge.id, edge.from, edge.to, edge.fromPort, edge.toPort, edge.kind, edge.members,
                points, reversed = edge.reversed, family = edge.family)
        }
        val flat = FrameLayout(items, links, result.width, result.height, failure = result.failure)
        val wrap = if (group.mode == Lanes.Ranks || request.routed.isNotEmpty() || request.passes.isNotEmpty()) BlueprintEngine.Wrapped(flat) else BlueprintEngine.wrapLayers(flat, framed, options.gaps.card)
        val wrapped = wrap.layout
        val gates = request.doors.map { door ->
            val x = wrap.shift(result.nodes.getOrElse(door.box * 2) { 0.0 })
            val y = result.nodes.getOrElse(door.box * 2 + 1) { 0.0 } + BlueprintEngine.DoorSize / 2
            (if (door.exit) x else x + BlueprintEngine.DoorSize) to y
        }
        val exits = LinkedHashMap<String, Pair<Double, Double>>()
        val entries = LinkedHashMap<String, Pair<Double, Double>>()
        request.doors.forEachIndexed { at, door -> (if (door.exit) exits else entries)[door.root] = gates[at] }
        val departures = HashMap<String, List<Pair<Double, Double>>>()
        val arrivals = HashMap<String, List<Pair<Double, Double>>>()
        request.passes.forEach { pass ->
            val door = request.doors[pass.door]
            val gate = gates[pass.door]
            val box = wrapped.cards[pass.member] ?: return@forEach
            val child = flats[pass.member]
            val end = if (pass.inner) {
                val at = (if (door.exit) child?.exits else child?.entries)?.get(door.root) ?: return@forEach
                (if (door.exit) box.x + box.width else box.x) to box.y + BlueprintEngine.FrameTop + at.second
            } else BlueprintEngine.anchorIn(box, pass.port, door.exit, if (pass.member in framed) BlueprintEngine.FrameTop / 2 else BlueprintEngine.HeaderHeight / 2)
            val raw = result.edges.getOrNull(pass.line)
            val route = if (pass.member in wrap.moved || raw == null || raw.size < 4) BlueprintEngine.sample(if (door.exit) BlueprintEngine.bezier(end, gate) else BlueprintEngine.bezier(gate, end))
            else BlueprintEngine.pinned(BlueprintEngine.pinned(BlueprintEngine.shifted(BlueprintEngine.packed(raw, false), wrap.shift), gate, door.exit), end, !door.exit)
            val ox = box.x + BlueprintEngine.FrameSide
            val oy = box.y + BlueprintEngine.FrameTop
            pass.edges.forEach { id ->
                if (door.exit) {
                    val inner = if (pass.inner) child?.departures?.get(id) ?: return@forEach else null
                    departures[id] = if (inner == null) route else BlueprintEngine.stitch(listOf(BlueprintEngine.translate(inner, ox, oy), route))
                } else {
                    val inner = if (pass.inner) child?.arrivals?.get(id) ?: return@forEach else null
                    arrivals[id] = if (inner == null) route else BlueprintEngine.stitch(listOf(route, BlueprintEngine.translate(inner, ox, oy)))
                }
            }
        }
        if (framed.isEmpty()) return FrameLayout(wrapped.cards, wrapped.links, wrapped.width, wrapped.height, wrapped.frames, wrapped.failure, exits, entries, departures, arrivals)
        val connected = wrapped.links.map { link ->
            fun leg(id: String, exit: Boolean): List<Pair<Double, Double>>? {
                val member = memberIn(group.key, id)?.takeIf { it != id } ?: return null
                val box = wrapped.cards.getValue(member)
                val child = flats.getValue(member)
                val points = (if (exit) child.departures else child.arrivals)[link.id] ?: return null
                return BlueprintEngine.translate(points, box.x + BlueprintEngine.FrameSide, box.y + BlueprintEngine.FrameTop)
            }
            val departure = leg(link.from, true)
            val arrival = leg(link.to, false)
            if (departure == null && arrival == null) link else link.copy(
                points = BlueprintEngine.stitch(listOfNotNull(departure, link.trace, arrival)), curve = false)
        }
        val cards = LinkedHashMap<String, Card>()
        val nested = ArrayList<Frame>()
        val inner = ArrayList<Link>()
        wrapped.cards.values.forEach { item ->
            if (item.id !in framed) {
                cards[item.id] = item
                return@forEach
            }
            val flat = flats[item.id]
            val child = frames.getValue(item.id)
            val ox = item.x + BlueprintEngine.FrameSide
            val oy = item.y + BlueprintEngine.FrameTop
            nested += Frame(child.key, child.label, item.x, item.y, item.width, item.height,
                child.nodes.filter { it.inner == null }.mapTo(LinkedHashSet()) { it.id }, child.detail, child.muted, group.key, child.mode, child.loose, item.lane)
            flat?.cards?.values?.forEach { card -> cards[card.id] = card.copy(x = card.x + ox, y = card.y + oy) }
            flat?.links?.forEach { link -> inner += link.copy(points = BlueprintEngine.translate(link.points, ox, oy)) }
            flat?.frames?.forEach { frame -> nested += frame.copy(x = frame.x + ox, y = frame.y + oy) }
        }
        return FrameLayout(cards, connected + inner, wrapped.width, wrapped.height, nested, result.failure, exits, entries, departures, arrivals)
    }

    fun <K> assemble(key: K, flats: Map<String, FrameLayout>, aspect: Double): BlueprintLayout<K> {
        val blocks = groups.mapNotNull { group -> flats[group.key]?.let { BlueprintEngine.Block(group, it) } }
        val cards = LinkedHashMap<String, Card>()
        val links = ArrayList<Link>()
        val roots = ArrayList<Frame>()
        val nested = ArrayList<Frame>()
        val routed = inside.values.flatMapTo(HashSet()) { list -> list.filter { !it.curved }.map { it.id } }
        val keyed = blocks.associateBy { it.group.key }
        val crossing = joined.filter { it.id !in routed && it.id !in overlays && rootOf[it.from] != rootOf[it.to] && rootOf[it.from] in keyed && rootOf[it.to] in keyed }
        val beside = HashMap<String, MutableSet<String>>()
        joined.forEach { edge ->
            val from = rootOf[edge.from]?.takeIf { edge.id in overlays && it in keyed } ?: return@forEach
            val to = rootOf[edge.to]?.takeIf { it in keyed && it != from } ?: return@forEach
            beside.getOrPut(from) { HashSet() } += to
            beside.getOrPut(to) { HashSet() } += from
        }
        val flow = if (crossing.isEmpty() || options.packed) null else flow(blocks, keyed, crossing, aspect, beside)
        val placement = flow?.let { blocks.map { block -> block to it.origins.getValue(block.group.key) } }
            ?: if (options.fill) BlueprintEngine.fill(blocks, aspect) else BlueprintEngine.pack(blocks, aspect)
        val origins = placement.associate { (block, origin) -> block.group.key to origin }
        placement.forEach { (block, origin) ->
            val (x, y) = origin
            val ox = x + BlueprintEngine.FrameSide
            val oy = y + BlueprintEngine.FrameTop
            block.layout.cards.values.forEach { card -> cards[card.id] = card.copy(x = card.x + ox, y = card.y + oy) }
            block.layout.links.forEach { link -> links += link.copy(points = BlueprintEngine.translate(link.points, ox, oy)) }
            block.layout.frames.forEach { frame -> nested += frame.copy(x = frame.x + ox, y = frame.y + oy) }
            roots += Frame(block.group.key, block.group.label, x, y, block.width, block.height,
                block.group.nodes.filter { it.inner == null && it.id in cards }.mapTo(LinkedHashSet()) { it.id }, block.group.detail, block.group.muted, lanes = block.group.mode, loose = block.group.loose)
        }
        val boxes = nested.associateBy { it.key }
        fun middle(id: String) = if (id in cards) BlueprintEngine.HeaderHeight / 2 else BlueprintEngine.FrameTop / 2
        joined.forEach { edge ->
            if (edge.id in routed) return@forEach
            val from: Bounds = cards[edge.from] ?: boxes[edge.from] ?: return@forEach
            val to: Bounds = cards[edge.to] ?: boxes[edge.to] ?: return@forEach
            val start = BlueprintEngine.anchorIn(from, edge.fromPort, true, middle(edge.from))
            val end = BlueprintEngine.anchorIn(to, edge.toPort, false, middle(edge.to))
            val source = rootOf[edge.from]
            val target = rootOf[edge.to]
            val trunk = flow?.trunks?.get(source to target)?.takeIf { !edge.curved && source != target && it.size >= 2 }
            val departure = trunk?.let { leg(keyed, origins, source, edge.id, true) }
            val arrival = trunk?.let { leg(keyed, origins, target, edge.id, false) }
            links += if (trunk != null && departure != null && arrival != null) Link(edge.id, edge.from, edge.to, edge.fromPort, edge.toPort, edge.kind, edge.members,
                BlueprintEngine.stitch(listOf(departure, trunk, arrival)), cross = true, reversed = edge.reversed, family = edge.family)
            else Link(edge.id, edge.from, edge.to, edge.fromPort, edge.toPort, edge.kind, edge.members, BlueprintEngine.bezier(start, end),
                cross = source != target, reversed = edge.reversed, family = edge.family, curve = true)
        }
        var left = 0.0
        var top = 0.0
        var right = maxOf(roots.maxOfOrNull { it.x + it.width } ?: 0.0, flow?.width ?: 0.0)
        var bottom = maxOf(roots.maxOfOrNull { it.y + it.height } ?: 0.0, flow?.height ?: 0.0)
        links.forEach { link -> link.trace.forEach { (x, y) ->
            left = minOf(left, x); top = minOf(top, y)
            right = maxOf(right, x); bottom = maxOf(bottom, y)
        } }
        val width = right - left
        val height = bottom - top
        val failures = flats.values.mapNotNull { it.failure }
        if (left == 0.0 && top == 0.0) return BlueprintLayout(key, cards, roots + nested, links, width, height, failures)
        return BlueprintLayout(key, cards.mapValues { (_, card) -> card.copy(x = card.x - left, y = card.y - top) },
            (roots + nested).map { it.copy(x = it.x - left, y = it.y - top) },
            links.map { it.copy(points = BlueprintEngine.translate(it.points, -left, -top)) }, width, height, failures)
    }

    /** Written as whole numbers always were, so that a layout kept under the default gaps is still found. */
    private fun Double.option(): String = if (this == toInt().toDouble()) toInt().toString() else toString()

    private companion object {
        const val Stretch = 2.0
        const val RowGap = 96.0
        const val RowCost = 0.08
        const val CutShare = 1.0
        const val Tries = 6
        const val Spur = 16.0
        const val CompactGain = 0.05
        val ColumnLimits = listOf(2.0, 1.5, 1.2, 1.0)
    }

    private class Flow(val origins: Map<String, Pair<Double, Double>>, val trunks: Map<Pair<String?, String?>, List<Pair<Double, Double>>>, val width: Double, val height: Double)

    private fun leg(keyed: Map<String, BlueprintEngine.Block>, origins: Map<String, Pair<Double, Double>>, root: String?, id: String, departure: Boolean): List<Pair<Double, Double>>? {
        val layout = keyed[root]?.layout ?: return null
        val (x, y) = origins[root] ?: return null
        val points = (if (departure) layout.departures else layout.arrivals)[id] ?: return null
        return BlueprintEngine.translate(points, x + BlueprintEngine.FrameSide, y + BlueprintEngine.FrameTop)
    }

    private fun anchorWithin(block: BlueprintEngine.Block, id: String, port: String?, provides: Boolean): Double? {
        block.layout.cards[id]?.let { return BlueprintEngine.FrameTop + BlueprintEngine.anchorIn(it, port, provides, BlueprintEngine.HeaderHeight / 2).second }
        return block.layout.frames.firstOrNull { it.key == id }?.let { BlueprintEngine.FrameTop + it.y + BlueprintEngine.FrameTop / 2 }
    }

    private fun flow(blocks: List<BlueprintEngine.Block>, keyed: Map<String, BlueprintEngine.Block>, crossing: List<FrameEdge>, aspect: Double, beside: Map<String, Set<String>>): Flow {
        val pairs = LinkedHashMap<Pair<String, String>, MutableList<FrameEdge>>()
        crossing.forEach { edge -> pairs.getOrPut(rootOf.getValue(edge.from) to rootOf.getValue(edge.to)) { ArrayList() } += edge }
        val joined = HashMap<String, String>()
        fun head(key: String): String = generateSequence(key) { joined[it] }.last()
        pairs.keys.forEach { (from, to) -> val one = head(from); val other = head(to); if (one != other) joined[other] = one }
        val parts = blocks.groupBy { head(it.group.key) }.values.sortedByDescending { part -> part.sumOf { it.width * it.height } }
        if (parts.size == 1) return laid(blocks, keyed, pairs, aspect)
        fun settled(part: List<BlueprintEngine.Block>): Flow = part.singleOrNull()?.let { Flow(mapOf(it.group.key to (0.0 to 0.0)), emptyMap(), it.width, it.height) }
            ?: part.mapTo(HashSet()) { it.group.key }.let { keys -> laid(part, keyed, pairs.filterKeys { it.first in keys }, aspect) }
        return tucked(settled(parts.first()), keyed, parts.drop(1).map(::settled), aspect, beside)
    }

    private fun tucked(core: Flow, keyed: Map<String, BlueprintEngine.Block>, islands: List<Flow>, aspect: Double, beside: Map<String, Set<String>>): Flow {
        val gap = BlueprintEngine.GroupGap
        val taken = core.origins.map { (key, origin) -> keyed.getValue(key).let { doubleArrayOf(origin.first, origin.second, origin.first + it.width, origin.second + it.height) } }.toMutableList()
        val corridors = core.trunks.values.flatMap { it.zipWithNext() }.map { (a, b) -> doubleArrayOf(minOf(a.first, b.first), minOf(a.second, b.second), maxOf(a.first, b.first), maxOf(a.second, b.second)) }
        fun clear(box: DoubleArray, margin: Double, x: Double, y: Double, width: Double, height: Double) =
            x - margin >= box[2] || x + width + margin <= box[0] || y - margin >= box[3] || y + height + margin <= box[1]
        val origins = LinkedHashMap(core.origins)
        val trunks = HashMap(core.trunks)
        var width = core.width
        var height = core.height
        islands.sortedWith(compareByDescending<Flow> { it.height }.thenByDescending { it.width }).forEach { island ->
            fun reach(x: Double, y: Double) = floor(maxOf(maxOf(width, x + island.width) / aspect, maxOf(height, y + island.height)))
            val drawn = island.origins.keys.flatMapTo(HashSet()) { beside[it].orEmpty() }.mapNotNull { key ->
                origins[key]?.let { (left, top) -> keyed.getValue(key).let { doubleArrayOf(left, top, left + it.width, top + it.height) } }
            }
            fun apart(x: Double, y: Double) = drawn.sumOf { maxOf(0.0, it[0] - x - island.width, x - it[2]) + maxOf(0.0, it[1] - y - island.height, y - it[3]) }
            val xs = (listOf(0.0, width + gap) + taken.flatMap { listOf(it[2] + gap, it[0], it[0] - gap - island.width) }).filter { it >= 0 }.distinct()
            val ys = (listOf(0.0) + taken.flatMap { listOf(it[3] + gap, it[1], it[1] - gap - island.height) }).filter { it >= 0 }.distinct()
            val (x, y) = ys.flatMap { y -> xs.map { x -> x to y } }
                .filter { (x, y) -> taken.all { clear(it, gap, x, y, island.width, island.height) } && corridors.all { clear(it, gap / 2, x, y, island.width, island.height) } }
                .minWith(compareBy<Pair<Double, Double>>({ reach(it.first, it.second) }, { apart(it.first, it.second) }, { it.second }, { it.first }))
            island.origins.forEach { (key, at) -> origins[key] = x + at.first to y + at.second }
            island.trunks.forEach { (pair, points) -> trunks[pair] = BlueprintEngine.translate(points, x, y) }
            taken += doubleArrayOf(x, y, x + island.width, y + island.height)
            width = maxOf(width, x + island.width)
            height = maxOf(height, y + island.height)
        }
        return Flow(origins, trunks, width, height)
    }

    private fun laid(blocks: List<BlueprintEngine.Block>, keyed: Map<String, BlueprintEngine.Block>, pairs: Map<Pair<String, String>, List<FrameEdge>>, aspect: Double): Flow {
        val ports = HashMap<String, MutableList<LayeredPort>>()
        val edges = ArrayList<LayeredEdge>()
        pairs.entries.forEachIndexed { i, (pair, members) ->
            val (a, b) = pair
            val out = keyed.getValue(a).layout.exits[b]?.let { BlueprintEngine.FrameTop + it.second }
                ?: members.mapNotNull { anchorWithin(keyed.getValue(a), it.from, it.fromPort, true) }.takeIf { it.isNotEmpty() }?.average() ?: (keyed.getValue(a).height / 2)
            val into = keyed.getValue(b).layout.entries[a]?.let { BlueprintEngine.FrameTop + it.second }
                ?: members.mapNotNull { anchorWithin(keyed.getValue(b), it.to, it.toPort, false) }.takeIf { it.isNotEmpty() }?.average() ?: (keyed.getValue(b).height / 2)
            ports.getOrPut(a) { ArrayList() } += LayeredPort("o$i", true, out)
            ports.getOrPut(b) { ArrayList() } += LayeredPort("i$i", false, into)
            edges += LayeredEdge("f$i", a, b, "o$i", "i$i", members.sumOf { it.members.size.coerceAtLeast(1) })
        }
        val nodes = blocks.map { LayeredNode(it.group.key, it.width, it.height, ports[it.group.key].orEmpty()) }
        val area = blocks.sumOf { (it.width + BlueprintEngine.GroupGap) * (it.height + BlueprintEngine.GroupGap) }
        val even = sqrt(area / aspect)
        val tallest = blocks.maxOf { it.height }
        fun spacing(limit: Double, compact: Boolean) = LayeredSpacing(node = BlueprintEngine.GroupGap, layer = BlueprintEngine.GroupGap * 1.5, edge = 10.0,
            component = BlueprintEngine.GroupGap, aspect = aspect, wrapHeight = maxOf(limit * even, tallest), align = LayeredAlign.West, compact = compact)
        fun reach(flow: Flow) = maxOf(flow.width / aspect, flow.height)
        val free = arranged(blocks, nodes, edges, pairs, spacing(ColumnLimits.first(), false), aspect)
        val tight = ColumnLimits.flatMap { limit -> listOf(false, true).map { compact -> spacing(limit, compact) } }.drop(1)
            .map { arranged(blocks, nodes, edges, pairs, it, aspect) }.minBy(::reach)
        return if (reach(tight) < reach(free) * (1 - CompactGain)) tight else free
    }

    private fun arranged(blocks: List<BlueprintEngine.Block>, nodes: List<LayeredNode>, edges: List<LayeredEdge>, pairs: Map<Pair<String, String>, List<FrameEdge>>, spacing: LayeredSpacing, aspect: Double): Flow {
        val whole = Layered.layout(nodes, edges, spacing)
        val trunks = HashMap<Pair<String?, String?>, List<Pair<Double, Double>>>()
        val snake = wrapped(whole, nodes, edges, spacing, aspect)
        if (snake != null) {
            pairs.keys.forEachIndexed { i, pair -> trunks[pair] = snake.trunks.getValue(i) }
            return Flow(blocks.indices.associate { blocks[it].group.key to snake.origins[it] }, trunks, snake.width, snake.height)
        }
        pairs.keys.forEachIndexed { i, pair -> trunks[pair] = BlueprintEngine.packed(whole.routes[i], false) }
        return Flow(blocks.indices.associate { blocks[it].group.key to (whole.x[it] to whole.y[it]) }, trunks, whole.width, whole.height)
    }

    private fun wrapped(whole: LayeredResult, nodes: List<LayeredNode>, edges: List<LayeredEdge>, spacing: LayeredSpacing, aspect: Double): Snake? {
        fun misfit(width: Double, height: Double) = abs(ln(width / height.coerceAtLeast(1.0) / aspect))
        val single = misfit(whole.width, whole.height)
        return rows(whole, nodes, edges, aspect).take(Tries)
            .map { (rows, penalty) -> snake(rows, nodes, edges, spacing).let { it to misfit(it.width, it.height) + penalty } }
            .filter { it.second < single }
            .minByOrNull { it.second }?.first
    }

    private fun rows(whole: LayeredResult, nodes: List<LayeredNode>, edges: List<LayeredEdge>, aspect: Double): List<Pair<List<List<List<Int>>>, Double>> {
        val wide = whole.width / whole.height.coerceAtLeast(1.0)
        if (wide < aspect * Stretch) return emptyList()
        val bands = ArrayList<MutableList<Int>>()
        var reach = Double.NEGATIVE_INFINITY
        nodes.indices.sortedBy { whole.x[it] }.forEach { i ->
            if (bands.isEmpty() || whole.x[i] >= reach) bands += mutableListOf(i) else bands.last() += i
            reach = maxOf(reach, whole.x[i] + nodes[i].width)
        }
        if (bands.size < 4) return emptyList()
        val left = bands.map { band -> band.minOf { whole.x[it] } }
        val right = bands.map { band -> band.maxOf { whole.x[it] + nodes[it].width } }
        val top = bands.map { band -> band.minOf { whole.y[it] } }
        val bottom = bands.map { band -> band.maxOf { whole.y[it] + nodes[it].height } }
        fun split(limit: Double): List<IntRange> {
            val chunks = ArrayList<IntRange>()
            var start = 0
            for (next in 1..bands.size) if (next == bands.size || right[next] - left[start] > limit) { chunks += start until next; start = next }
            return chunks
        }
        val index = HashMap<String, Int>().also { map -> nodes.forEachIndexed { i, node -> map[node.id] = i } }
        val bandOf = IntArray(nodes.size).also { of -> bands.forEachIndexed { b, band -> band.forEach { of[it] = b } } }
        val mass = edges.sumOf { it.weight }.coerceAtLeast(1).toDouble()
        return bands.indices.flatMap { i -> (i until bands.size).map { j -> right[j] - left[i] } }.distinct().map(::split).distinctBy { chunks -> chunks.map { it.first } }
            .filter { chunks -> chunks.size >= 2 && chunks.none { it.first == it.last } }
            .map { chunks ->
                val chunkOf = IntArray(bands.size).also { of -> chunks.forEachIndexed { c, chunk -> chunk.forEach { of[it] = c } } }
                val cuts = CutShare * edges.sumOf { edge ->
                    val from = chunkOf[bandOf[index.getValue(edge.from)]]
                    val to = chunkOf[bandOf[index.getValue(edge.to)]]
                    edge.weight * if (to >= from) (to - from).toDouble() else 2.0 * (from - to)
                } / mass
                val width = chunks.maxOf { right[it.last] - left[it.first] }
                val height = chunks.sumOf { chunk -> chunk.maxOf { bottom[it] } - chunk.minOf { top[it] } } + (chunks.size - 1) * RowGap
                val penalty = RowCost * (chunks.size - 1) + cuts
                Triple(chunks.map { chunk -> chunk.map { bands[it] } }, penalty, abs(ln(width / height / aspect)) + penalty)
            }
            .sortedBy { it.third }
            .map { it.first to it.second }
    }

    private class Snake(val origins: List<Pair<Double, Double>>, val trunks: Map<Int, List<Pair<Double, Double>>>, val width: Double, val height: Double)

    private class Row(val nodes: List<LayeredNode>, val edges: List<LayeredEdge>, val layout: LayeredResult) {
        val bands: List<DoubleArray> = ArrayList<DoubleArray>().also { merged ->
            nodes.indices.map { doubleArrayOf(layout.x[it], layout.x[it] + nodes[it].width) }.sortedBy { it[0] }.forEach { span ->
                val last = merged.lastOrNull()
                if (last != null && span[0] <= last[1]) last[1] = maxOf(last[1], span[1]) else merged += span
            }
        }
        fun at(id: String) = nodes.indexOfFirst { it.id == id }
        fun band(x: Double) = bands.indexOfFirst { x >= it[0] - 1e-6 && x <= it[1] + 1e-6 }.coerceAtLeast(0)
        fun route(id: String, dx: Double, dy: Double) = BlueprintEngine.translate(BlueprintEngine.packed(layout.routes[edges.indexOfFirst { it.id == id }], false), dx, dy)
    }

    private fun snake(rows: List<List<List<Int>>>, nodes: List<LayeredNode>, edges: List<LayeredEdge>, spacing: LayeredSpacing): Snake {
        val index = HashMap<String, Int>().also { map -> nodes.forEachIndexed { i, node -> map[node.id] = i } }
        val rowOf = IntArray(nodes.size).also { of -> rows.forEachIndexed { r, row -> row.flatten().forEach { of[it] = r } } }
        fun source(e: Int) = rowOf[index.getValue(edges[e].from)]
        fun target(e: Int) = rowOf[index.getValue(edges[e].to)]
        val laid = rows.mapIndexed { r, row ->
            val members = row.flatMapIndexed { band, blocks -> blocks.map { val node = nodes[it]; LayeredNode(node.id, node.width, node.height, node.ports, node.rank, band, node.anchor) } }
            val links = edges.indices.filter { source(it) == r && target(it) == r }.map { edges[it] }
            Row(members, links, Layered.layout(members, links, spacing))
        }
        fun x(i: Int) = laid[rowOf[i]].let { row -> row.layout.x[row.at(nodes[i].id)] }
        fun y(i: Int) = laid[rowOf[i]].let { row -> row.layout.y[row.at(nodes[i].id)] }
        fun offset(i: Int, port: String?) = nodes[i].ports.firstOrNull { it.id == port }?.offset ?: nodes[i].anchor
        class Hop(val e: Int) {
            val from = index.getValue(edges[e].from)
            val to = index.getValue(edges[e].to)
            val r = rowOf[from]
            val s = rowOf[to]
            val sx = x(from) + nodes[from].width
            val sy = y(from) + offset(from, edges[e].fromPort)
            val tx = x(to)
            val ty = y(to) + offset(to, edges[e].toPort)
            val down = s > r
            val drop = laid[r].band(x(from))
            val rise = laid[s].band(tx) - 1
            val near = if (down) r + 1 else r
            val far = if (down) s else s + 1
            var dropX = 0.0
            var riseX = 0.0
            var marginX = 0.0
            var nearY = 0.0
            var farY = 0.0
        }
        val hops = edges.indices.filter { source(it) != target(it) }.map(::Hop)
        val edge = spacing.edge
        val columns = HashMap<Pair<Int, Int>, Pair<MutableList<Hop>, MutableList<Hop>>>()
        hops.forEach { hop ->
            columns.getOrPut(hop.r to hop.drop) { ArrayList<Hop>() to ArrayList() }.first += hop
            columns.getOrPut(hop.s to hop.rise) { ArrayList<Hop>() to ArrayList() }.second += hop
        }
        columns.forEach { (key, lists) ->
            val bands = laid[key.first].bands
            val gap = key.second
            val drops = lists.first.sortedWith(compareBy<Hop> { if (it.down) 0 else 1 }.thenBy { if (it.down) -it.sy else it.sy })
            val rises = lists.second.sortedWith(compareBy<Hop> { if (it.down) 0 else 1 }.thenBy { if (it.down) -it.ty else it.ty })
            when {
                gap < 0 -> rises.forEachIndexed { k, hop -> hop.riseX = bands.first()[0] - Spur - (rises.size - 1 - k) * edge }
                gap >= bands.size - 1 -> drops.forEachIndexed { k, hop -> hop.dropX = bands.last()[1] + Spur + k * edge }
                else -> {
                    val left = bands[gap][1]
                    val right = bands[gap + 1][0]
                    val margin = minOf(Spur, (right - left) / 3)
                    val count = drops.size + rises.size
                    val step = if (count > 1) minOf(edge, (right - left - 2 * margin) / (count - 1)) else 0.0
                    drops.forEachIndexed { k, hop -> hop.dropX = left + margin + k * step }
                    rises.forEachIndexed { k, hop -> hop.riseX = right - margin - (rises.size - 1 - k) * step }
                }
            }
        }
        val leftmost = minOf(0.0, hops.minOfOrNull { it.riseX } ?: 0.0)
        hops.filter { abs(it.s - it.r) > 1 }.forEachIndexed { k, hop -> hop.marginX = leftmost - Spur - k * edge }
        val inset = -minOf(leftmost, hops.minOfOrNull { if (abs(it.s - it.r) > 1) it.marginX else 0.0 } ?: 0.0) + if (hops.any { it.riseX < 0 || abs(it.s - it.r) > 1 }) edge else 0.0
        class Run(val hop: Hop, val start: Double, val end: Double, val near: Boolean) {
            val low = minOf(start, end)
            val high = maxOf(start, end)
            val rising = if (hop.down) start else end
            val falling = if (hop.down) end else start
            var level = 0
        }
        val runs = HashMap<Int, MutableList<Run>>()
        hops.forEach { hop ->
            if (abs(hop.s - hop.r) == 1) runs.getOrPut(hop.near) { ArrayList() } += Run(hop, hop.dropX, hop.riseX, true)
            else {
                runs.getOrPut(hop.near) { ArrayList() } += Run(hop, hop.dropX, hop.marginX, true)
                runs.getOrPut(hop.far) { ArrayList() } += Run(hop, hop.marginX, hop.riseX, false)
            }
        }
        val levels = IntArray(rows.size + 1)
        runs.forEach { (g, list) ->
            fun inside(x: Double, run: Run) = x >= run.low - 0.5 && x <= run.high + 0.5
            val clearance = 3 * edge
            val low = DoubleArray(list.size) { list[it].low }
            val high = DoubleArray(list.size) { list[it].high }
            val slot = WireSlots.assign(
                low = low,
                high = high,
                clearance = clearance,
                crossings = { above, below ->
                    val riseHit = if (inside(list[below].rising, list[above])) 1 else 0
                    val fallHit = if (inside(list[above].falling, list[below])) 1 else 0
                    riseHit + fallHit
                },
                key = { -list[it].start },
            ).slots
            list.forEachIndexed { k, run -> run.level = slot[k] }
            levels[g] = slot.max() + 1
        }
        val gaps = DoubleArray(rows.size + 1) { g -> if (g == 0 || g == rows.size) 0.0 else maxOf(RowGap, 2 * Spur + levels[g] * edge) }
        val tops = DoubleArray(rows.size)
        rows.indices.forEach { r -> tops[r] = (if (r == 0) 0.0 else tops[r - 1] + laid[r - 1].layout.height) + gaps[r] }
        runs.forEach { (g, list) ->
            val top = tops[g - 1] + laid[g - 1].layout.height
            list.forEach { run -> if (run.near) run.hop.nearY = top + Spur + run.level * edge else run.hop.farY = top + Spur + run.level * edge }
        }
        val trunks = HashMap<Int, List<Pair<Double, Double>>>()
        edges.indices.forEach { e -> if (source(e) == target(e)) trunks[e] = laid[source(e)].route(edges[e].id, inset, tops[source(e)]) }
        hops.forEach { hop ->
            val start = hop.sx + inset to tops[hop.r] + hop.sy
            val end = hop.tx + inset to tops[hop.s] + hop.ty
            val dropX = hop.dropX + inset
            val riseX = hop.riseX + inset
            trunks[hop.e] = BlueprintEngine.stitch(listOf(
                if (abs(hop.s - hop.r) == 1) listOf(start, dropX to start.second, dropX to hop.nearY, riseX to hop.nearY, riseX to end.second, end)
                else listOf(start, dropX to start.second, dropX to hop.nearY, hop.marginX + inset to hop.nearY, hop.marginX + inset to hop.farY, riseX to hop.farY, riseX to end.second, end),
            ))
        }
        val origins = nodes.indices.map { i -> (inset + x(i)) to (tops[rowOf[i]] + y(i)) }
        val right = maxOf(laid.maxOf { it.layout.width }, hops.maxOfOrNull { it.dropX + Spur } ?: 0.0) + inset
        return Snake(origins, trunks, right, tops.last() + laid.last().layout.height)
    }
}
