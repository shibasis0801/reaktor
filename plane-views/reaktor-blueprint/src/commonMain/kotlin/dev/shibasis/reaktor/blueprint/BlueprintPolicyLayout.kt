package dev.shibasis.reaktor.blueprint

internal object BlueprintPolicyLayout {
    private const val COLUMN_GAP = 140.0
    private const val ROW_GAP = 40.0
    private const val FALLBACK_SPACING_X = 280.0
    private const val FALLBACK_SPACING_Y = 140.0
    private const val OUTER_MARGIN = 48.0

    fun <K> layoutAnchored(
        key: K,
        groups: List<BlueprintGroup>,
        edges: List<BlueprintEdge>,
        policy: GeometryPolicy.Anchored,
    ): BlueprintLayout<K> {
        val allNodes = collectLeafNodes(groups)
        val cards = LinkedHashMap<String, Card>(allNodes.size)
        var fallbackIndex = 0
        for ((groupKey, node) in allNodes) {
            val pins = BlueprintEngine.pinsOf(node)
            val width = policy.placements[node.id]?.width ?: node.body?.width ?: BlueprintEngine.CardWidth
            val height = policy.placements[node.id]?.height
                ?: node.body?.height
                ?: BlueprintEngine.cardHeight(node.rows ?: pins.size)
            val placed = policy.placements[node.id]
            val (x, y) = if (placed != null) {
                placed.x to placed.y
            } else {
                val col = fallbackIndex % 4
                val row = fallbackIndex / 4
                fallbackIndex++
                (OUTER_MARGIN + col * FALLBACK_SPACING_X) to (OUTER_MARGIN + row * FALLBACK_SPACING_Y)
            }
            cards[node.id] = Card(
                id = node.id,
                x = x,
                y = y,
                width = width,
                height = height,
                pins = pins,
                folded = node.folded,
                lane = node.lane,
                pinHeader = node.pinHeader,
            )
            check(groupKey.isNotEmpty())
        }
        return assemblePolicyLayout(key, groups, edges, cards, policy.placements)
    }

    fun <K> layoutSchematic(
        key: K,
        groups: List<BlueprintGroup>,
        edges: List<BlueprintEdge>,
        policy: GeometryPolicy.Schematic,
    ): BlueprintLayout<K> {
        val allNodes = collectLeafNodes(groups)
        val groupedByCol = allNodes.groupBy { (_, node) -> policy.columnByNode[node.id] ?: node.lane }
        val sortedCols = groupedByCol.keys.sorted()
        val cards = LinkedHashMap<String, Card>(allNodes.size)
        var cursorX = OUTER_MARGIN
        for (col in sortedCols) {
            val entries = groupedByCol.getValue(col)
                .sortedWith(compareBy<Pair<String, BlueprintNode>> { policy.rowByNode[it.second.id] ?: Int.MAX_VALUE }
                    .thenBy { it.second.id })
            var maxColWidth = BlueprintEngine.CardWidth
            var cursorY = OUTER_MARGIN
            for ((_, node) in entries) {
                val pins = BlueprintEngine.pinsOf(node)
                val width = node.body?.width ?: BlueprintEngine.CardWidth
                val height = node.body?.height ?: BlueprintEngine.cardHeight(node.rows ?: pins.size)
                maxColWidth = maxOf(maxColWidth, width)
                cards[node.id] = Card(
                    id = node.id,
                    x = cursorX,
                    y = cursorY,
                    width = width,
                    height = height,
                    pins = pins,
                    folded = node.folded,
                    lane = col,
                    pinHeader = node.pinHeader,
                )
                cursorY += height + ROW_GAP
            }
            cursorX += maxColWidth + COLUMN_GAP
        }
        return assemblePolicyLayout(key, groups, edges, cards)
    }

    private fun <K> assemblePolicyLayout(
        key: K,
        groups: List<BlueprintGroup>,
        edges: List<BlueprintEdge>,
        cards: Map<String, Card>,
        placements: Map<String, FixedPlacement> = emptyMap(),
    ): BlueprintLayout<K> {
        val frames = buildFrames(groups, cards).map { frame -> placements[frame.key]?.let { frame.at(it) } ?: frame }
        val links = edges.mapNotNull { edge ->
            if (edge.from !in cards || edge.to !in cards) return@mapNotNull null
            val start = BlueprintEngine.anchor(cards, edge.from, edge.fromPort, provides = true)
            val end = BlueprintEngine.anchor(cards, edge.to, edge.toPort, provides = false)
            Link(
                id = edge.id,
                from = edge.from,
                to = edge.to,
                fromPort = edge.fromPort,
                toPort = edge.toPort,
                kind = edge.kind,
                members = listOf(edge.id),
                points = BlueprintEngine.bezier(start, end),
                reversed = edge.reversed,
                family = edge.family,
                curve = true,
            )
        }
        val width = maxOf(
            cards.values.maxOfOrNull { it.x + it.width } ?: 0.0,
            frames.maxOfOrNull { it.x + it.width } ?: 0.0,
        ) + OUTER_MARGIN
        val height = maxOf(
            cards.values.maxOfOrNull { it.y + it.height } ?: 0.0,
            frames.maxOfOrNull { it.y + it.height } ?: 0.0,
        ) + OUTER_MARGIN
        return BlueprintLayout(
            key = key,
            cards = cards,
            frames = frames,
            links = links,
            width = width,
            height = height,
        )
    }

    /** A frame whose own box was placed keeps that box, whatever its cards take up. */
    private fun Frame.at(box: FixedPlacement): Frame =
        if (box.width == null || box.height == null) this
        else copy(x = box.x, y = box.y, width = box.width, height = box.height)

    private fun collectLeafNodes(groups: List<BlueprintGroup>): List<Pair<String, BlueprintNode>> {
        val out = ArrayList<Pair<String, BlueprintNode>>()
        fun walk(group: BlueprintGroup) {
            for (node in group.nodes) {
                val nested = node.group
                if (nested == null) out += group.key to node else walk(nested)
            }
        }
        groups.forEach(::walk)
        return out
    }

    private fun buildFrames(groups: List<BlueprintGroup>, cards: Map<String, Card>): List<Frame> {
        val frames = ArrayList<Frame>()
        fun walk(group: BlueprintGroup, parentKey: String?): Set<String> {
            val direct = LinkedHashSet<String>()
            val descendants = LinkedHashSet<String>()
            for (node in group.nodes) {
                val nested = node.group
                if (nested == null) {
                    if (node.id in cards) {
                        direct += node.id
                        descendants += node.id
                    }
                } else {
                    descendants += walk(nested, group.key)
                }
            }
            val memberCards = descendants.mapNotNull(cards::get)
            if (memberCards.isNotEmpty()) {
                val left = memberCards.minOf { it.x } - BlueprintEngine.FrameSide
                val top = memberCards.minOf { it.y } - BlueprintEngine.FrameTop
                val right = memberCards.maxOf { it.x + it.width } + BlueprintEngine.FrameSide
                val bottom = memberCards.maxOf { it.y + it.height } + BlueprintEngine.FrameSide
                frames += Frame(
                    key = group.key,
                    label = group.label,
                    x = left,
                    y = top,
                    width = right - left,
                    height = bottom - top,
                    nodes = direct,
                    detail = group.detail,
                    muted = group.muted,
                    parent = parentKey,
                    lanes = group.mode,
                    loose = group.loose,
                )
            }
            return descendants
        }
        groups.forEach { walk(it, null) }
        return frames
    }
}
