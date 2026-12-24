package dev.shibasis.reaktor.surface.target

import dev.shibasis.reaktor.surface.SurfaceTargetKind
import kotlin.math.max
import kotlin.math.min

data class ElementBounds(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    val left: Float get() = x
    val top: Float get() = y
    val right: Float get() = x + width
    val bottom: Float get() = y + height
    val area: Float get() = if (width > 0f && height > 0f) width * height else 0f
    val isEmpty: Boolean get() = width <= 0f || height <= 0f

    fun contains(px: Float, py: Float): Boolean =
        !isEmpty && px in left..right && py in top..bottom

    fun intersection(other: ElementBounds): ElementBounds? {
        val ix = max(left, other.left)
        val iy = max(top, other.top)
        val ir = min(right, other.right)
        val ib = min(bottom, other.bottom)
        val iw = ir - ix
        val ih = ib - iy
        return if (iw > 0f && ih > 0f) ElementBounds(ix, iy, iw, ih) else null
    }

    fun containsBounds(inner: ElementBounds, slack: Float = 2f): Boolean =
        left <= inner.left + slack &&
            top <= inner.top + slack &&
            right >= inner.right - slack &&
            bottom >= inner.bottom - slack

    companion object {
        val Zero = ElementBounds(0f, 0f, 0f, 0f)
    }
}

data class ElementSemantics(
    val role: String? = null,
    val label: String? = null,
    val contentText: String? = null,
    val actions: Set<String> = emptySet(),
    val states: Set<String> = emptySet(),
    val enabled: Boolean = true,
    val focusable: Boolean = false,
) {
    val hasLabel: Boolean get() = !label.isNullOrBlank()
    val hasContentText: Boolean get() = !contentText.isNullOrBlank()
    val hasAccessibleName: Boolean get() = hasLabel || hasContentText
    val isInteractive: Boolean get() = actions.isNotEmpty()
}

data class ElementProvenance(
    val anchor: SourceAnchor? = null,
    val route: String? = null,
    val graphNodeId: String? = null,
    val elementId: String? = null,
)

data class ElementNode(
    val id: String,
    val parentId: String? = null,
    val kind: String,
    val contractId: String? = null,
    val bounds: ElementBounds = ElementBounds.Zero,
    val semantics: ElementSemantics = ElementSemantics(),
    val fields: Map<String, String?> = emptyMap(),
    val slots: List<String> = emptyList(),
    val provenance: ElementProvenance = ElementProvenance(),
) {
    init {
        require(id.isNotBlank()) { "ElementNode id must not be blank" }
        require(kind.isNotBlank()) { "ElementNode kind must not be blank" }
    }

    val stableElementId: String get() = provenance.elementId?.takeIf(String::isNotBlank) ?: id
}

data class ViewportMetrics(
    val widthDp: Float,
    val heightDp: Float,
    val density: Float = 1f,
    val textScale: Float = 1f,
    val rightToLeft: Boolean = false,
) {
    init {
        require(widthDp >= 0f && widthDp.isFinite()) { "Viewport widthDp must be finite and non-negative" }
        require(heightDp >= 0f && heightDp.isFinite()) { "Viewport heightDp must be finite and non-negative" }
        require(density > 0f && density.isFinite()) { "Viewport density must be positive and finite" }
        require(textScale > 0f && textScale.isFinite()) { "Viewport textScale must be positive and finite" }
    }
}

data class InspectionSnapshot(
    val targetId: String,
    val targetKind: SurfaceTargetKind,
    val revision: Long,
    val viewport: ViewportMetrics,
    val nodes: List<ElementNode>,
    val truncated: Boolean = false,
    val themeId: String? = null,
) {
    fun node(id: String): ElementNode? =
        nodes.firstOrNull { it.id == id || it.provenance.elementId == id }

    fun hitTest(x: Float, y: Float): ElementNode? {
        val depths = computeDepthMap(nodes)
        return nodes
            .filter { it.bounds.contains(x, y) }
            .maxWithOrNull(compareBy<ElementNode> { depths[it.id] ?: 0 }.thenByDescending { -it.bounds.area })
    }

    fun filter(query: SnapshotQuery): InspectionSnapshot {
        val byId = nodes.associateBy(ElementNode::id)
        val children = nodes.groupBy(ElementNode::parentId)
        val roots = resolveRoots(nodes, byId, query.rootId)
        val collected = ArrayList<ElementNode>(min(nodes.size, query.maxNodes))
        var wasTruncated = truncated

        fun visit(node: ElementNode, depth: Int) {
            if (depth > query.maxDepth || collected.size >= query.maxNodes) {
                wasTruncated = true
                return
            }
            if (query.kindFilter == null || node.kind == query.kindFilter) {
                collected += node
            }
            children[node.id].orEmpty().forEach { child -> visit(child, depth + 1) }
        }
        roots.forEach { visit(it, 0) }
        return copy(nodes = collected, truncated = wasTruncated)
    }
}

enum class ElementChangeKind {
    Added,
    Updated,
    Moved,
    Removed,
}

data class FieldDelta(
    val name: String,
    val before: String?,
    val after: String?,
)

data class ElementPatch(
    val id: String,
    val change: ElementChangeKind,
    val node: ElementNode? = null,
    val fieldDeltas: List<FieldDelta> = emptyList(),
    val boundsChanged: Boolean = false,
    val semanticsChanged: Boolean = false,
    val anchorChanged: Boolean = false,
    val parentChanged: Boolean = false,
)

data class DeltaBudget(
    val maxUpserted: Int = 192,
    val maxRemoved: Int = 192,
    val maxNodes: Int = 4096,
)

data class ElementTreeDelta(
    val targetId: String,
    val fromRevision: Long,
    val toRevision: Long,
    val upserted: List<ElementNode>,
    val removed: List<String>,
    val patches: List<ElementPatch>,
    val fullReset: Boolean = false,
) {
    val isEmpty: Boolean get() = upserted.isEmpty() && removed.isEmpty() && !fullReset
    val changedCount: Int get() = upserted.size + removed.size

    fun withinBudget(budget: DeltaBudget = DeltaBudget()): Boolean =
        upserted.size <= budget.maxUpserted &&
            removed.size <= budget.maxRemoved &&
            patches.size <= budget.maxNodes
}

fun computeElementDelta(
    previous: InspectionSnapshot?,
    current: InspectionSnapshot,
): ElementTreeDelta {
    if (previous == null || previous.targetId != current.targetId || previous.revision > current.revision) {
        val patches = current.nodes.map { node ->
            ElementPatch(id = node.id, change = ElementChangeKind.Added, node = node)
        }
        return ElementTreeDelta(
            targetId = current.targetId,
            fromRevision = previous?.revision ?: 0L,
            toRevision = current.revision,
            upserted = current.nodes,
            removed = emptyList(),
            patches = patches,
            fullReset = true,
        )
    }

    val beforeById = previous.nodes.associateBy(ElementNode::id)
    val afterById = current.nodes.associateBy(ElementNode::id)
    val upserted = ArrayList<ElementNode>()
    val patches = ArrayList<ElementPatch>()

    for (node in current.nodes) {
        val prior = beforeById[node.id]
        if (prior == null) {
            upserted += node
            patches += ElementPatch(id = node.id, change = ElementChangeKind.Added, node = node)
        } else if (prior != node) {
            upserted += node
            patches += diffElementNode(prior, node)
        }
    }

    val removed = ArrayList<String>()
    for (prior in previous.nodes) {
        if (prior.id !in afterById) {
            removed += prior.id
            patches += ElementPatch(id = prior.id, change = ElementChangeKind.Removed)
        }
    }

    return ElementTreeDelta(
        targetId = current.targetId,
        fromRevision = previous.revision,
        toRevision = current.revision,
        upserted = upserted,
        removed = removed,
        patches = patches,
        fullReset = false,
    )
}

fun applyElementDelta(
    previous: InspectionSnapshot?,
    delta: ElementTreeDelta,
    viewport: ViewportMetrics,
    targetKind: SurfaceTargetKind = previous?.targetKind ?: SurfaceTargetKind.Studio,
    themeId: String? = previous?.themeId,
): InspectionSnapshot {
    if (delta.fullReset || previous == null) {
        return InspectionSnapshot(
            targetId = delta.targetId,
            targetKind = targetKind,
            revision = delta.toRevision,
            viewport = viewport,
            nodes = delta.upserted,
            themeId = themeId,
        )
    }
    require(previous.targetId == delta.targetId) {
        "Cannot apply delta for target '${delta.targetId}' onto '${previous.targetId}'"
    }
    require(previous.revision == delta.fromRevision) {
        "Delta base revision ${delta.fromRevision} does not match snapshot revision ${previous.revision}"
    }

    val removedSet = delta.removed.toHashSet()
    val upsertedById = delta.upserted.associateBy(ElementNode::id)
    val nextNodes = ArrayList<ElementNode>(previous.nodes.size + delta.upserted.size)
    val emitted = HashSet<String>(previous.nodes.size + delta.upserted.size)

    for (node in previous.nodes) {
        if (node.id in removedSet) continue
        val replacement = upsertedById[node.id] ?: node
        nextNodes += replacement
        emitted += replacement.id
    }
    for (node in delta.upserted) {
        if (emitted.add(node.id)) {
            nextNodes += node
        }
    }

    return InspectionSnapshot(
        targetId = delta.targetId,
        targetKind = targetKind,
        revision = delta.toRevision,
        viewport = viewport,
        nodes = nextNodes,
        themeId = themeId,
    )
}

private fun diffElementNode(before: ElementNode, after: ElementNode): ElementPatch {
    val parentChanged = before.parentId != after.parentId
    val fieldDeltas = diffFields(before.fields, after.fields)
    val boundsChanged = before.bounds != after.bounds
    val semanticsChanged = before.semantics != after.semantics
    val anchorChanged = before.provenance.anchor != after.provenance.anchor
    val change = if (parentChanged) ElementChangeKind.Moved else ElementChangeKind.Updated
    return ElementPatch(
        id = after.id,
        change = change,
        node = after,
        fieldDeltas = fieldDeltas,
        boundsChanged = boundsChanged,
        semanticsChanged = semanticsChanged,
        anchorChanged = anchorChanged,
        parentChanged = parentChanged,
    )
}

private fun diffFields(before: Map<String, String?>, after: Map<String, String?>): List<FieldDelta> {
    val keys = (before.keys + after.keys).sorted()
    val deltas = ArrayList<FieldDelta>()
    for (key in keys) {
        val prev = before[key]
        val next = after[key]
        if (prev != next) {
            deltas += FieldDelta(name = key, before = prev, after = next)
        }
    }
    return deltas
}

private fun resolveRoots(
    nodes: List<ElementNode>,
    byId: Map<String, ElementNode>,
    rootId: String?,
): List<ElementNode> {
    if (rootId.isNullOrBlank()) {
        return nodes.filter { it.parentId == null || it.parentId !in byId }
    }
    val direct = byId[rootId] ?: nodes.firstOrNull { it.provenance.elementId == rootId }
    return listOfNotNull(direct)
}

internal fun computeDepthMap(nodes: List<ElementNode>): Map<String, Int> {
    val byId = nodes.associateBy(ElementNode::id)
    val depths = HashMap<String, Int>(nodes.size)
    for (node in nodes) {
        var depth = 0
        var parent = node.parentId
        val seen = hashSetOf(node.id)
        while (parent != null && parent in byId && seen.add(parent)) {
            depth++
            parent = byId[parent]?.parentId
        }
        depths[node.id] = depth
    }
    return depths
}
