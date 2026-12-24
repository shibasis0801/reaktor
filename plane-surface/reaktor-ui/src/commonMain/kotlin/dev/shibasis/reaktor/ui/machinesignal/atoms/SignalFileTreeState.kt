package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal

enum class SignalTreeKeyAction { MoveUp, MoveDown, ExpandOrChild, CollapseOrParent, Activate }

@Immutable
data class SignalTreeNode<T>(
    val id: String,
    val label: String,
    val payload: T,
    val children: List<SignalTreeNode<T>> = emptyList(),
    val expandable: Boolean = children.isNotEmpty(),
    val badge: String? = null,
    val badgeInk: InkRole = Ink.Muted,
    val glyph: String? = null,
    val glyphInk: InkRole = Ink.Muted,
)

@Immutable
data class SignalTreeRow<T>(
    val node: SignalTreeNode<T>,
    val depth: Int,
    val expanded: Boolean,
    val hasChildren: Boolean,
    val matchedQuery: Boolean,
    val parentId: String? = null,
)

@Immutable
data class SignalTreeConfig<T>(
    val rowHeight: Dp = 28.dp,
    val indentStep: Dp = MachineSignal.Space.s4,
    val showIndentGuides: Boolean = true,
    val emptyTitle: String = "No items",
    val emptyDetail: String = "No matching entries.",
    val onActivate: ((SignalTreeNode<T>) -> Unit)? = null,
    val iconSlot: (@Composable (SignalTreeRow<T>) -> Unit)? = null,
    val trailingSlot: (@Composable (SignalTreeRow<T>) -> Unit)? = null,
)

@Immutable
data class SignalTreeState<T>(
    val roots: List<SignalTreeNode<T>>,
    val expandedIds: Set<String> = emptySet(),
    val selectedId: String? = null,
    val filterQuery: String = "",
) {
    val visibleRows: List<SignalTreeRow<T>>
        get() = flattenVisibleRows(roots, expandedIds, filterQuery.trim())

    fun select(id: String?): SignalTreeState<T> = copy(selectedId = id)

    fun withFilter(query: String): SignalTreeState<T> = copy(filterQuery = query)

    fun toggleExpanded(id: String): SignalTreeState<T> =
        if (id in expandedIds) copy(expandedIds = expandedIds - id) else copy(expandedIds = expandedIds + id)

    fun setExpanded(id: String, expanded: Boolean): SignalTreeState<T> =
        if (expanded) copy(expandedIds = expandedIds + id) else copy(expandedIds = expandedIds - id)

    fun expandAll(): SignalTreeState<T> = copy(expandedIds = collectExpandableIds(roots))

    fun collapseAll(): SignalTreeState<T> = copy(expandedIds = emptySet())

    fun onKeyAction(action: SignalTreeKeyAction): SignalTreeState<T> {
        val rows = visibleRows
        if (rows.isEmpty()) return this
        val currentIndex = rows.indexOfFirst { it.node.id == selectedId }
        return when (action) {
            SignalTreeKeyAction.MoveUp -> moveSelection(rows, currentIndex, delta = -1)
            SignalTreeKeyAction.MoveDown -> moveSelection(rows, currentIndex, delta = 1)
            SignalTreeKeyAction.ExpandOrChild -> expandOrStepInto(rows, currentIndex)
            SignalTreeKeyAction.CollapseOrParent -> collapseOrStepOut(rows, currentIndex)
            SignalTreeKeyAction.Activate -> if (currentIndex >= 0) this else copy(selectedId = rows.first().node.id)
        }
    }

    private fun moveSelection(rows: List<SignalTreeRow<T>>, currentIndex: Int, delta: Int): SignalTreeState<T> {
        val nextIndex = when {
            currentIndex < 0 && delta > 0 -> 0
            currentIndex < 0 -> rows.lastIndex
            else -> (currentIndex + delta).coerceIn(0, rows.lastIndex)
        }
        return copy(selectedId = rows[nextIndex].node.id)
    }

    private fun expandOrStepInto(rows: List<SignalTreeRow<T>>, currentIndex: Int): SignalTreeState<T> {
        if (currentIndex < 0) return copy(selectedId = rows.first().node.id)
        val row = rows[currentIndex]
        if (!row.hasChildren) return this
        if (!row.expanded) return setExpanded(row.node.id, expanded = true)
        val nextRow = rows.getOrNull(currentIndex + 1)
        return if (nextRow != null && nextRow.depth > row.depth) copy(selectedId = nextRow.node.id) else this
    }

    private fun collapseOrStepOut(rows: List<SignalTreeRow<T>>, currentIndex: Int): SignalTreeState<T> {
        if (currentIndex < 0) return copy(selectedId = rows.first().node.id)
        val row = rows[currentIndex]
        if (row.hasChildren && row.expanded && filterQuery.isBlank()) {
            return setExpanded(row.node.id, expanded = false)
        }
        return row.parentId?.let { copy(selectedId = it) } ?: this
    }
}

internal fun <T> flattenVisibleRows(
    roots: List<SignalTreeNode<T>>,
    expandedIds: Set<String>,
    query: String,
): List<SignalTreeRow<T>> {
    val rows = mutableListOf<SignalTreeRow<T>>()
    if (query.isEmpty()) {
        appendUnfiltered(roots, depth = 0, parentId = null, expandedIds = expandedIds, target = rows)
    } else {
        appendFiltered(roots, depth = 0, parentId = null, query = query, target = rows)
    }
    return rows
}

private fun <T> appendUnfiltered(
    nodes: List<SignalTreeNode<T>>,
    depth: Int,
    parentId: String?,
    expandedIds: Set<String>,
    target: MutableList<SignalTreeRow<T>>,
) {
    for (node in nodes) {
        val hasChildren = node.expandable || node.children.isNotEmpty()
        val expanded = hasChildren && node.id in expandedIds
        target += SignalTreeRow(
            node = node,
            depth = depth,
            expanded = expanded,
            hasChildren = hasChildren,
            matchedQuery = false,
            parentId = parentId,
        )
        if (expanded && node.children.isNotEmpty()) {
            appendUnfiltered(node.children, depth + 1, node.id, expandedIds, target)
        }
    }
}

private fun <T> appendFiltered(
    nodes: List<SignalTreeNode<T>>,
    depth: Int,
    parentId: String?,
    query: String,
    target: MutableList<SignalTreeRow<T>>,
): Boolean {
    var anyIncluded = false
    for (node in nodes) {
        val selfMatch = node.label.contains(query, ignoreCase = true)
        val childRows = mutableListOf<SignalTreeRow<T>>()
        val childMatch = appendFiltered(node.children, depth + 1, node.id, query, childRows)
        if (selfMatch || childMatch) {
            anyIncluded = true
            val hasChildren = node.expandable || node.children.isNotEmpty()
            target += SignalTreeRow(
                node = node,
                depth = depth,
                expanded = childMatch,
                hasChildren = hasChildren,
                matchedQuery = selfMatch,
                parentId = parentId,
            )
            target += childRows
        }
    }
    return anyIncluded
}

private fun <T> collectExpandableIds(nodes: List<SignalTreeNode<T>>): Set<String> {
    val ids = linkedSetOf<String>()
    fun walk(list: List<SignalTreeNode<T>>) {
        for (node in list) {
            if (node.expandable || node.children.isNotEmpty()) ids += node.id
            if (node.children.isNotEmpty()) walk(node.children)
        }
    }
    walk(nodes)
    return ids
}
