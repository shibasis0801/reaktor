package dev.shibasis.reaktor.blueprint.layout

import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.graph.LayoutRequest
import kotlin.math.abs

/**
 * Canonical layouts remain cacheable. Only presentation of a matching scene inherits placements.
 * Unchanged siblings are hard constraints. New and resized cards relax their own position first.
 */
object StickyRegionLayouter {
    fun <K> settle(
        previous: BlueprintLayout<*>,
        next: BlueprintLayout<K>,
        checkActive: () -> Unit = {},
    ): BlueprintLayout<K> {
        if (previous === next || next.layoutFailures.isNotEmpty()) return next
        if (previous.cards.keys.none(next.cards::containsKey)) return next
        val placedCards = place(previous, next, checkActive)
        if (placedCards == next.cards && !hasOverlappingSiblingFrames(next.frames)) return next
        val (cards, frames) = separateFrames(previous, next.frames, placedCards, checkActive)
        val routes = Routes(previous, next, cards, frames)
        val links = next.links.map { link ->
            checkActive()
            routes.route(link)
        }
        val right = maxOf(cards.values.maxOf { it.right }, frames.maxOfOrNull { it.right } ?: 0.0)
        val bottom = maxOf(cards.values.maxOf { it.bottom }, frames.maxOfOrNull { it.bottom } ?: 0.0)
        return next.copy(
            cards = cards,
            frames = frames,
            links = links,
            width = maxOf(right, links.maxOfOrNull { it.points.maxOfOrNull { point -> point.first } ?: 0.0 } ?: 0.0),
            height = maxOf(bottom, links.maxOfOrNull { it.points.maxOfOrNull { point -> point.second } ?: 0.0 } ?: 0.0),
        )
    }

    internal fun compatible(previous: BlueprintLayout<*>, next: BlueprintLayout<*>): Boolean {
        val old = previous.key as? LayoutRequest ?: return false
        val new = next.key as? LayoutRequest ?: return false
        return old.copy(hidden = new.hidden, expandedFlows = new.expandedFlows, aspect = new.aspect) == new &&
            (old.after != null || old.aspect == new.aspect)
    }

    private fun place(
        previous: BlueprintLayout<*>,
        next: BlueprintLayout<*>,
        checkActive: () -> Unit,
    ): Map<String, Card> {
        val owners = next.owners()
        val oldOwners = previous.owners()
        val anchors = hashMapOf<String?, Pair<Double, Double>>()
        val placed = hashMapOf<String, Card>()
        val changed = mutableListOf<Card>()
        for (card in next.cards.values.sortedBy { it.id }) {
            checkActive()
            val old = previous.cards[card.id]
            val owner = owners[card.id]
            if (old == null || oldOwners[card.id] != owner) {
                changed += card
                continue
            }
            anchors.getOrPut(owner) { old.x - card.x to old.y - card.y }
            if (card.width <= old.width && card.height <= old.height) {
                placed[card.id] = card.copy(x = old.x, y = old.y)
            } else changed += card
        }
        val framesByKey = next.frames.associateBy { it.key }
        fun sameHierarchy(a: String?, b: String?): Boolean {
            if (a == null || b == null) return a == b
            if (a == b) return true
            var cursor = framesByKey[a]?.parent
            var guard = 0
            while (cursor != null && guard++ < next.frames.size) {
                if (cursor == b) return true
                cursor = framesByKey[cursor]?.parent
            }
            cursor = framesByKey[b]?.parent
            guard = 0
            while (cursor != null && guard++ < next.frames.size) {
                if (cursor == a) return true
                cursor = framesByKey[cursor]?.parent
            }
            return false
        }
        fun foreignFrameBoxes(owner: String?): List<Bounds> {
            val grouped = HashMap<String, MutableList<Card>>()
            for ((id, c) in placed) {
                val other = owners[id] ?: continue
                if (!sameHierarchy(owner, other)) {
                    grouped.getOrPut(other) { ArrayList() }.add(c)
                }
            }
            return grouped.map { (key, members) ->
                val left = members.minOf { it.x } - BlueprintEngine.FrameSide
                val top = members.minOf { it.y } - BlueprintEngine.FrameTop
                val right = members.maxOf { it.right } + BlueprintEngine.FrameSide
                val bottom = members.maxOf { it.bottom } + BlueprintEngine.FrameSide
                Frame(key, "", left, top, right - left, bottom - top, emptySet(), emptyList(), false)
            }
        }
        for (card in changed.sortedBy { it.id !in previous.cards }) {
            checkActive()
            val owner = owners[card.id]
            val offset = anchors[owner] ?: (0.0 to 0.0)
            val old = previous.cards[card.id]?.takeIf { owner == oldOwners[card.id] }
            val desired = card.copy(
                x = old?.x ?: (card.x + offset.first).coerceAtLeast(BlueprintEngine.FrameSide),
                y = old?.y ?: (card.y + offset.second).coerceAtLeast(BlueprintEngine.FrameTop),
            )
            val obstacles: List<Bounds> = if (owner == null) {
                placed.values.toList()
            } else {
                val ownOrRelated = placed.entries.filter { (id, _) -> sameHierarchy(owner, owners[id]) }.map { it.value }
                ownOrRelated + foreignFrameBoxes(owner)
            }
            placed[card.id] = nearest(desired, obstacles)
        }
        return next.cards.mapValues { (id, _) -> placed.getValue(id) }
    }

    private fun hasOverlappingSiblingFrames(frames: List<Frame>): Boolean {
        if (frames.size <= 1) return false
        val byParent = frames.groupBy { it.parent }
        for ((parentKey, siblings) in byParent) {
            if (siblings.size <= 1) continue
            val gap = if (parentKey == null) BlueprintEngine.GroupGap else BlueprintEngine.CardGap
            for (i in siblings.indices) {
                for (j in i + 1 until siblings.size) {
                    if (siblings[i].intersects(siblings[j], gap)) return true
                }
            }
        }
        return false
    }

    private fun BlueprintLayout<*>.owners() = buildMap<String, String> {
        frames.forEach { frame -> frame.nodes.forEach { put(it, frame.key) } }
    }

    private fun nearest(candidate: Card, occupied: Collection<Bounds>): Card {
        val gap = BlueprintEngine.CardGap
        if (occupied.none { candidate.intersects(it, gap) }) return candidate
        val horizontal = occupied.filter { it.y < candidate.bottom + gap && it.bottom + gap > candidate.y }
        val vertical = occupied.filter { it.x < candidate.right + gap && it.right + gap > candidate.x }
        val xs = gaps(horizontal.map { it.x to it.right }, candidate.width, BlueprintEngine.FrameSide)
        val ys = gaps(vertical.map { it.y to it.bottom }, candidate.height, BlueprintEngine.FrameTop)
        val options = xs.map { candidate.copy(x = it) } + ys.map { candidate.copy(y = it) }
        return options.minBy { abs(it.x - candidate.x) + abs(it.y - candidate.y) }
    }

    private fun gaps(spans: List<Pair<Double, Double>>, extent: Double, start: Double, gap: Double = BlueprintEngine.CardGap): List<Double> {
        val options = mutableListOf<Double>()
        var cursor = start
        for ((left, right) in spans.sortedBy { it.first }) {
            if (cursor + extent <= left - gap) {
                options += cursor
                options += left - gap - extent
            }
            cursor = maxOf(cursor, right + gap)
        }
        options += cursor
        return options
    }

    private fun nearestBounds(candidate: Frame, occupied: Collection<Bounds>, gap: Double, startX: Double, startY: Double): Frame {
        if (occupied.none { candidate.intersects(it, gap) }) return candidate
        val horizontal = occupied.filter { it.y < candidate.bottom + gap && it.bottom + gap > candidate.y }
        val vertical = occupied.filter { it.x < candidate.right + gap && it.right + gap > candidate.x }
        val xs = gaps(horizontal.map { it.x to it.right }, candidate.width, startX, gap)
        val ys = gaps(vertical.map { it.y to it.bottom }, candidate.height, startY, gap)
        val options = xs.map { candidate.copy(x = it) } + ys.map { candidate.copy(y = it) }
        return options.minBy { abs(it.x - candidate.x) + abs(it.y - candidate.y) }
    }

    private fun separateFrames(
        previous: BlueprintLayout<*>,
        nextFrames: List<Frame>,
        cards: Map<String, Card>,
        checkActive: () -> Unit,
    ): Pair<Map<String, Card>, List<Frame>> {
        if (nextFrames.size <= 1) return cards to enclose(nextFrames, cards)
        val movedCards = HashMap(cards)
        val framesByKey = nextFrames.associateBy { it.key }
        val children = nextFrames.groupBy { it.parent?.takeIf(framesByKey::containsKey) }
        val prevFrames = previous.frames.associateBy { it.key }
        val descendantsCache = HashMap<String, Set<String>>()
        fun descendantCards(key: String): Set<String> = descendantsCache.getOrPut(key) {
            val frame = framesByKey[key] ?: return@getOrPut emptySet()
            val direct = frame.nodes.filter { it in movedCards }
            val sub = children[key].orEmpty().flatMap { descendantCards(it.key) }
            (direct + sub).toHashSet()
        }
        val depthOf = HashMap<String, Int>(nextFrames.size * 2)
        fun depth(key: String): Int = depthOf.getOrPut(key) {
            var d = 0
            var cursor = framesByKey[key]?.parent?.takeIf(framesByKey::containsKey)
            var guard = 0
            while (cursor != null && guard++ < nextFrames.size) {
                d++
                cursor = framesByKey[cursor]?.parent?.takeIf(framesByKey::containsKey)
            }
            d
        }
        nextFrames.forEach { depth(it.key) }
        val fitted = HashMap<String, Frame>(nextFrames.size * 2)
        fun fitFrame(frame: Frame): Frame {
            val members: List<Bounds> = frame.nodes.mapNotNull(movedCards::get) +
                children[frame.key].orEmpty().map { fitted[it.key] ?: fitFrame(it) }
            val result = if (members.isEmpty()) frame else {
                val left = members.minOf { it.x } - BlueprintEngine.FrameSide
                val top = members.minOf { it.y } - BlueprintEngine.FrameTop
                frame.copy(
                    x = left,
                    y = top,
                    width = members.maxOf { it.right } - left + BlueprintEngine.FrameSide,
                    height = members.maxOf { it.bottom } - top + BlueprintEngine.FrameSide,
                )
            }
            fitted[frame.key] = result
            return result
        }
        fun translateSubtree(key: String, dx: Double, dy: Double) {
            if (dx == 0.0 && dy == 0.0) return
            for (cardId in descendantCards(key)) {
                movedCards[cardId]?.let { movedCards[cardId] = it.copy(x = it.x + dx, y = it.y + dy) }
            }
            fun shiftFrames(frameKey: String) {
                fitted[frameKey]?.let { fitted[frameKey] = it.copy(x = it.x + dx, y = it.y + dy) }
                children[frameKey].orEmpty().forEach { shiftFrames(it.key) }
            }
            shiftFrames(key)
        }
        val ownedCardIds = nextFrames.flatMapTo(HashSet()) { it.nodes }
        val framelessCards = movedCards.values.filter { it.id !in ownedCardIds }
        val parentKeys = children.keys.sortedByDescending { key -> if (key == null) -1 else depth(key) }
        for (parentKey in parentKeys) {
            checkActive()
            val siblings = children[parentKey].orEmpty().map { fitFrame(it) }
            val directCards: List<Bounds> = if (parentKey == null) framelessCards
                else framesByKey[parentKey]?.nodes.orEmpty().mapNotNull(movedCards::get)
            if (siblings.size + directCards.size <= 1) continue
            val gap = if (parentKey == null) BlueprintEngine.GroupGap else BlueprintEngine.CardGap
            val startX = if (parentKey == null) 0.0 else BlueprintEngine.FrameSide
            val startY = if (parentKey == null) 0.0 else BlueprintEngine.FrameTop
            val ordered = siblings.sortedWith(
                compareBy<Frame>(
                    { frame ->
                        val prev = prevFrames[frame.key]
                        prev == null || prev.x != frame.x || prev.y != frame.y ||
                            prev.width != frame.width || prev.height != frame.height
                    },
                    { it.x },
                    { it.y },
                    { it.key },
                ),
            )
            val occupied = ArrayList<Bounds>(directCards.size + ordered.size)
            occupied += directCards
            for (sibling in ordered) {
                checkActive()
                val placed = nearestBounds(sibling, occupied, gap, startX, startY)
                val dx = placed.x - sibling.x
                val dy = placed.y - sibling.y
                if (dx != 0.0 || dy != 0.0) {
                    translateSubtree(sibling.key, dx, dy)
                }
                occupied += fitted.getValue(sibling.key)
            }
            if (parentKey != null) {
                framesByKey[parentKey]?.let(::fitFrame)
            }
        }
        val finalFrames = enclose(nextFrames, movedCards)
        val minX = minOf(
            movedCards.values.minOfOrNull { it.x } ?: 0.0,
            finalFrames.minOfOrNull { it.x } ?: 0.0,
        )
        val minY = minOf(
            movedCards.values.minOfOrNull { it.y } ?: 0.0,
            finalFrames.minOfOrNull { it.y } ?: 0.0,
        )
        if (minX < 0.0 || minY < 0.0) {
            val sx = if (minX < 0.0) -minX else 0.0
            val sy = if (minY < 0.0) -minY else 0.0
            val shiftedCards = cards.keys.associateWith { id ->
                movedCards.getValue(id).let { it.copy(x = it.x + sx, y = it.y + sy) }
            }
            val shiftedFrames = finalFrames.map { it.copy(x = it.x + sx, y = it.y + sy) }
            return shiftedCards to shiftedFrames
        }
        return cards.keys.associateWith { movedCards.getValue(it) } to finalFrames
    }

    private fun enclose(frames: List<Frame>, cards: Map<String, Card>): List<Frame> {
        val children = frames.groupBy { it.parent }
        val settled = hashMapOf<String, Frame>()
        fun fit(frame: Frame): Frame = settled.getOrPut(frame.key) {
            val members: List<Bounds> = frame.nodes.mapNotNull(cards::get) + children[frame.key].orEmpty().map(::fit)
            if (members.isEmpty()) return@getOrPut frame
            val left = members.minOf { it.x } - BlueprintEngine.FrameSide
            val top = members.minOf { it.y } - BlueprintEngine.FrameTop
            frame.copy(
                x = left, y = top,
                width = members.maxOf { it.right } - left + BlueprintEngine.FrameSide,
                height = members.maxOf { it.bottom } - top + BlueprintEngine.FrameSide,
            )
        }
        return frames.map(::fit)
    }

    private class Routes(
        previous: BlueprintLayout<*>,
        next: BlueprintLayout<*>,
        private val cards: Map<String, Card>,
        frames: List<Frame>,
    ) {
        private val old = previous.links.associateBy { it.id }
        private val prior: Map<String, Bounds> = previous.frames.associateBy { it.key } + previous.cards
        private val canonical: Map<String, Bounds> = next.frames.associateBy { it.key } + next.cards
        private val settled: Map<String, Bounds> = frames.associateBy { it.key } + cards
        private val changed = cards.values.filter { it != prior[it.id] }

        fun route(link: Link): Link {
            val same = old[link.id]?.takeIf {
                link.from == it.from && link.to == it.to && link.fromPort == it.fromPort &&
                    link.toPort == it.toPort && link.reversed == it.reversed && link.curve == it.curve &&
                    prior[link.from] == settled[link.from] && prior[link.to] == settled[link.to]
            }
            if (same != null && !same.crossesAny(changed)) return link.copy(points = same.points)
            val start = link.points.firstOrNull()?.move(link.from) ?: return link
            val end = link.points.last().move(link.to) ?: return link
            val curved = BlueprintEngine.bezier(start, end)
            val candidate = link.copy(points = curved, curve = true)
            if (link.from == link.to) {
                val dx = start.first - link.points.first().first
                val dy = start.second - link.points.first().second
                return link.copy(points = BlueprintEngine.translate(link.points, dx, dy))
            }
            if (!candidate.crossesAny(cards.values)) return candidate
            val local = cards.values.asSequence().filter {
                it.id != link.from && it.id != link.to && it.inCorridor(start, end)
            }.take(MaxRouteObstacles + 1).toList()
            if (local.size > MaxRouteObstacles) return candidate
            val path = try {
                BlueprintEngine.openRoute(start, end, local)
            } catch (_: IllegalArgumentException) {
                return candidate
            }
            return link.copy(points = path, curve = false)
        }

        private fun Pair<Double, Double>.move(id: String): Pair<Double, Double> {
            val from = canonical[id] ?: return this
            val to = settled[id] ?: return this
            val right = abs(first - from.right) < abs(first - from.x)
            val dx = if (right) to.right - from.right else to.x - from.x
            return first + dx to second + to.y - from.y
        }

        private fun Link.crossesAny(obstacles: Collection<Card>): Boolean {
            if (obstacles.isEmpty()) return false
            val line = trace
            return obstacles.any { box ->
                box.id != from && box.id != to && (1 until line.size).any { index ->
                    val a = line[index - 1]
                    val b = line[index]
                    minOf(a.first, b.first) < box.right && maxOf(a.first, b.first) > box.x &&
                        minOf(a.second, b.second) < box.bottom && maxOf(a.second, b.second) > box.y
                }
            }
        }

        private fun Card.inCorridor(start: Pair<Double, Double>, end: Pair<Double, Double>): Boolean {
            val pad = BlueprintEngine.LayerGap
            return x < maxOf(start.first, end.first) + pad && right > minOf(start.first, end.first) - pad &&
                y < maxOf(start.second, end.second) + pad && bottom > minOf(start.second, end.second) - pad
        }
    }

    private const val MaxRouteObstacles = 64
    private val Bounds.right get() = x + width
    private val Bounds.bottom get() = y + height
    private fun Bounds.intersects(other: Bounds, gap: Double) =
        x < other.right + gap && right + gap > other.x && y < other.bottom + gap && bottom + gap > other.y
}
