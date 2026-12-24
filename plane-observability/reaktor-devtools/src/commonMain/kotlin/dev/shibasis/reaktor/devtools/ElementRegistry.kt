package dev.shibasis.reaktor.devtools

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * The element tree the workbench inspects.
 *
 * Compose does not expose its semantics owner outside the test artifact, and reaching for it
 * through platform internals would work on Android and not on iOS — which is the one thing this
 * design cannot afford. So the tree is registered rather than scraped: an element announces
 * itself, and in doing so it can carry what scraping could never recover, which is the graph node
 * and the route it belongs to.
 *
 * The cost of an untagged app is zero, and the cost of a tagged one is a map entry per element.
 */
class ElementRegistry {
    private val entries = atomic(emptyMap<String, RegisteredElement>())

    val size: Int get() = entries.value.size

    fun register(element: RegisteredElement) {
        entries.update { it + (element.id to element) }
    }

    fun updateBounds(id: String, left: Float, top: Float, right: Float, bottom: Float) {
        val current = entries.value
        val existing = current[id] ?: return
        if (existing.left == left && existing.top == top && existing.right == right && existing.bottom == bottom) return
        entries.update { map ->
            val latest = map[id] ?: return@update map
            if (latest.left == left && latest.top == top && latest.right == right && latest.bottom == bottom) map
            else map + (id to latest.copy(left = left, top = top, right = right, bottom = bottom))
        }
    }

    fun recordRecomposition(id: String) {
        recompositionCounts.update { current ->
            current + (id to ((current[id] ?: 0) + 1))
        }
    }

    fun recompositionCount(id: String): Int = recompositionCounts.value[id] ?: 0

    fun recompositionSnapshot(): Map<String, Int> = recompositionCounts.value

    private val recompositionCounts = atomic(emptyMap<String, Int>())

    fun unregister(id: String) {
        entries.update { it - id }
    }

    /**
     * A bounded snapshot, parents before children.
     *
     * Truncation is reported rather than silently applied: a tree that stopped at the node cap is
     * a different fact from a tree that ended.
     */
    fun snapshot(rootId: String = "", maxDepth: Int = 64, maxNodes: Int = 4096): SemanticsSnapshot {
        val current = entries.value
        val children = current.values.groupBy { it.parentId }
        val roots = if (rootId.isBlank()) {
            current.values.filter { it.parentId == null || it.parentId !in current }
        } else {
            listOfNotNull(current[rootId])
        }.sortedBy { it.order }

        val nodes = ArrayList<SemanticsNodeFact>(minOf(current.size, maxNodes))
        var truncated = false

        fun visit(element: RegisteredElement, depth: Int) {
            if (nodes.size >= maxNodes || depth > maxDepth) {
                truncated = true
                return
            }
            nodes += element.toFact(depth)
            children[element.id].orEmpty().sortedBy { it.order }.forEach { visit(it, depth + 1) }
        }
        roots.forEach { visit(it, 0) }

        return SemanticsSnapshot(nodes, truncated, DevToolsClock.nanos())
    }

    /** The action an element registered, if any. */
    fun activation(id: String): (() -> Unit)? = entries.value[id]?.onActivate

    /** The deepest registered element containing the point, which is what a tap resolves to. */
    fun hitTest(x: Float, y: Float): SemanticsNodeFact? =
        snapshot().nodes.filter { it.contains(x, y) }.maxByOrNull { it.depth }
}

data class RegisteredElement(
    val id: String,
    val parentId: String?,
    val order: Int,
    /**
     * The element's own action, if it has one.
     *
     * Semantic activation runs this instead of synthesising a touch at a coordinate. It survives
     * layout changes, works on an Apple device where HID injection needs idb, and records as the
     * intent the developer meant rather than as a pixel they happened to hit.
     */
    val onActivate: (() -> Unit)? = null,
    val role: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val testTag: String = "",
    val graphNodeId: String = "",
    val route: String = "",
    val enabled: Boolean = true,
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    fun toFact(depth: Int) = SemanticsNodeFact(
        id = id,
        parentId = parentId,
        depth = depth,
        role = role,
        text = text,
        contentDescription = contentDescription,
        testTag = testTag,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        enabled = enabled,
        clickable = clickable,
        scrollable = scrollable,
        graphNodeId = graphNodeId,
        route = route,
    )
}

class ComposeSemanticsProvider(
    private val inspector: PlatformInspector?,
    private val registry: ElementRegistry,
) : SemanticsProvider {
    override suspend fun capture(rootId: String, maxDepth: Int, maxNodes: Int): SemanticsSnapshot {
        val all = mergedTree(inspector, registry)
        val filtered = filterSemanticsTree(all, rootId, maxDepth)
        val clamped = filtered.nodes.take(maxNodes)
        val truncated = filtered.truncated || filtered.nodes.size > maxNodes
        return SemanticsSnapshot(clamped, truncated, DevToolsClock.nanos())
    }
}

internal data class FilteredSemantics(
    val nodes: List<SemanticsNodeFact>,
    val truncated: Boolean,
)

/**
 * Filters a flattened parent-linked semantics tree by optional [rootId] subtree and [maxDepth].
 */
internal fun filterSemanticsTree(
    nodes: List<SemanticsNodeFact>,
    rootId: String,
    maxDepth: Int,
): FilteredSemantics {
    if (nodes.isEmpty()) return FilteredSemantics(emptyList(), truncated = false)
    val byId = nodes.associateBy { it.id }
    val children = nodes.groupBy { it.parentId }
    val roots = if (rootId.isBlank()) {
        nodes.filter { it.parentId == null || it.parentId !in byId }
    } else {
        listOfNotNull(byId[rootId])
    }
    if (roots.isEmpty()) return FilteredSemantics(emptyList(), truncated = false)

    val out = ArrayList<SemanticsNodeFact>(nodes.size)
    var truncated = false
    fun visit(node: SemanticsNodeFact, depth: Int) {
        if (depth > maxDepth) {
            truncated = true
            return
        }
        out += if (node.depth == depth) node else node.copy(depth = depth)
        children[node.id].orEmpty().forEach { child -> visit(child, depth + 1) }
    }
    roots.forEach { visit(it, 0) }
    return FilteredSemantics(out, truncated)
}
