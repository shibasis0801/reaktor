package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class SignalSortDirection { Ascending, Descending }

enum class SignalColumnAlign { Start, Center, End }

enum class SignalTableRowStyle { Zebra, Dividers, Clean }

@Immutable
data class SignalSortState(
    val columnId: String,
    val direction: SignalSortDirection = SignalSortDirection.Ascending,
) {
    fun toggle(targetColumnId: String): SignalSortState = if (columnId == targetColumnId) {
        val flipped = if (direction == SignalSortDirection.Ascending) {
            SignalSortDirection.Descending
        } else {
            SignalSortDirection.Ascending
        }
        copy(direction = flipped)
    } else {
        SignalSortState(columnId = targetColumnId, direction = SignalSortDirection.Ascending)
    }
}

sealed interface SignalColumnWidth {
    @Immutable
    data class Fixed(val width: Dp) : SignalColumnWidth

    @Immutable
    data class Weight(val weight: Float, val minWidth: Dp = 72.dp) : SignalColumnWidth
}

@Immutable
data class SignalColumn<T>(
    val id: String,
    val header: String,
    val width: SignalColumnWidth = SignalColumnWidth.Weight(1f),
    val align: SignalColumnAlign = SignalColumnAlign.Start,
    val numeric: Boolean = false,
    val comparator: Comparator<T>? = null,
    val cell: @Composable (T) -> Unit,
) {
    val sortable: Boolean get() = comparator != null
}

sealed interface SignalTableContent<out T> {
    @Immutable
    data class Loading(val skeletonRows: Int = 8) : SignalTableContent<Nothing>

    @Immutable
    data class Empty(
        val title: String = "No rows",
        val detail: String = "Nothing matches the current view.",
        val glyph: String = "◇",
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
    ) : SignalTableContent<Nothing>

    @Immutable
    data class Ready<T>(val rows: List<T>) : SignalTableContent<T>
}

@Immutable
data class SignalTableConfig<T>(
    val sort: SignalSortState? = null,
    val onSortChange: ((SignalSortState) -> Unit)? = null,
    val selectedKey: Any? = null,
    val onSelectKey: ((Any, T) -> Unit)? = null,
    val onActivate: ((T) -> Unit)? = null,
    val rowHeight: Dp = 32.dp,
    val headerHeight: Dp = 30.dp,
    val rowStyle: SignalTableRowStyle = SignalTableRowStyle.Zebra,
    val trailingActionWidth: Dp = 76.dp,
    val trailingActions: (@Composable RowScope.(T) -> Unit)? = null,
)

fun <T> sortTableRows(
    rows: List<T>,
    columns: List<SignalColumn<T>>,
    sort: SignalSortState?,
): List<T> {
    if (sort == null || rows.size <= 1) return rows
    val comparator = columns.firstOrNull { it.id == sort.columnId }?.comparator ?: return rows
    val effective = when (sort.direction) {
        SignalSortDirection.Ascending -> comparator
        SignalSortDirection.Descending -> comparator.reversed()
    }
    return rows.sortedWith(effective)
}

fun <T> filterTableRows(
    rows: List<T>,
    query: String,
    matcher: (T, String) -> Boolean,
): List<T> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return rows
    return rows.filter { row -> matcher(row, trimmed) }
}

fun <T> nextTableSelectionIndex(
    rows: List<T>,
    rowKey: (T) -> Any,
    selectedKey: Any?,
    delta: Int,
): Int? {
    if (rows.isEmpty()) return null
    val current = rows.indexOfFirst { rowKey(it) == selectedKey }
    return when {
        current < 0 && delta >= 0 -> 0
        current < 0 -> rows.lastIndex
        else -> (current + delta).coerceIn(0, rows.lastIndex)
    }
}
