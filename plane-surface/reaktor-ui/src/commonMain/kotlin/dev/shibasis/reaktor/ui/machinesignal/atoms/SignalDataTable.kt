package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes

/**
 * Pro virtualized data grid with sticky sortable headers, tabular numeric alignment,
 * reserved-width hover actions, keyboard navigation, and 1:1 skeleton geometry.
 */
@Composable
fun <T> SignalDataTable(
    columns: List<SignalColumn<T>>,
    content: SignalTableContent<T>,
    rowKey: (T) -> Any,
    modifier: Modifier = Modifier,
    config: SignalTableConfig<T> = SignalTableConfig(),
    listState: LazyListState = rememberLazyListState(),
) {
    val colors = MachineSignal.colors
    val reservedActions = if (config.trailingActions != null) config.trailingActionWidth else 0.dp
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MachineSignal.shapes.control)
            .background(colors.surface)
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control),
    ) {
        SignalTableHeaderRow(columns = columns, config = config, reservedActionWidth = reservedActions)
        when (content) {
            is SignalTableContent.Loading -> SignalTableSkeletonBody(
                columns = columns,
                rowCount = content.skeletonRows,
                rowHeight = config.rowHeight,
                reservedActionWidth = reservedActions,
            )

            is SignalTableContent.Empty -> SignalEmptyState(
                title = content.title,
                detail = content.detail,
                glyph = content.glyph,
                actionLabel = content.actionLabel,
                onAction = content.onAction,
            )

            is SignalTableContent.Ready -> SignalTableReadyBody(
                columns = columns,
                rows = content.rows,
                rowKey = rowKey,
                config = config,
                listState = listState,
                reservedActionWidth = reservedActions,
            )
        }
    }
}

@Composable
fun SignalTableSkeleton(
    columns: List<SignalColumn<*>>,
    modifier: Modifier = Modifier,
    rowCount: Int = 8,
    rowHeight: Dp = 32.dp,
    headerHeight: Dp = 30.dp,
    reservedActionWidth: Dp = 0.dp,
) {
    val colors = MachineSignal.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MachineSignal.shapes.control)
            .background(colors.surface)
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(headerHeight)
                .background(colors.surfaceAlt)
                .padding(horizontal = MachineSignal.Space.s2_5),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            columns.forEach { col ->
                Box(columnModifier(col.width)) {
                    SignalSkeletonLine(widthFraction = 0.55f, height = 10.dp)
                }
            }
            if (reservedActionWidth > 0.dp) Spacer(Modifier.width(reservedActionWidth))
        }
        SignalTableSkeletonBody(columns, rowCount, rowHeight, reservedActionWidth)
    }
}

@Composable
fun SignalTableCellText(
    text: String,
    modifier: Modifier = Modifier,
    ink: InkRole = Ink.Text,
    numeric: Boolean = false,
    strong: Boolean = false,
) {
    val role = when {
        numeric && strong -> Type.Data.strong.code
        numeric -> Type.Data.code
        strong -> Type.Label.strong
        else -> Type.Label
    }
    SignalText(
        text = text,
        modifier = modifier,
        role = role,
        ink = ink,
        tabular = numeric,
        align = if (numeric) TextAlign.End else TextAlign.Unspecified,
    )
}

@Composable
private fun <T> SignalTableHeaderRow(
    columns: List<SignalColumn<T>>,
    config: SignalTableConfig<T>,
    reservedActionWidth: Dp,
) {
    val colors = MachineSignal.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(config.headerHeight)
            .background(colors.surfaceAlt)
            .drawBehind {
                drawLine(
                    color = colors.lineSubtle,
                    start = Offset(0f, size.height),
                    end = Offset(size.width, size.height),
                    strokeWidth = MachineSignal.Stroke.hairline.toPx(),
                )
            }
            .padding(horizontal = MachineSignal.Space.s2_5),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        columns.forEach { column ->
            SignalTableHeaderCell(column = column, sort = config.sort, onSortChange = config.onSortChange)
        }
        if (reservedActionWidth > 0.dp) {
            Spacer(Modifier.width(reservedActionWidth))
        }
    }
}

@Composable
private fun <T> RowScope.SignalTableHeaderCell(
    column: SignalColumn<T>,
    sort: SignalSortState?,
    onSortChange: ((SignalSortState) -> Unit)?,
) {
    val active = sort != null && sort.columnId == column.id
    val alignment = resolveColumnAlignment(column)
    val sortGlyph = when {
        !active -> null
        sort.direction == SignalSortDirection.Ascending -> "▲"
        else -> "▼"
    }
    val clickMod = if (column.sortable && onSortChange != null) {
        Modifier
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable {
                val next = sort?.toggle(column.id) ?: SignalSortState(column.id)
                onSortChange(next)
            }
    } else {
        Modifier
    }
    Box(
        modifier = columnModifier(column.width).then(clickMod),
        contentAlignment = alignment,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SignalText(
                text = column.header,
                role = Type.Meta.strong,
                ink = if (active) Ink.Accent else Ink.Muted,
            )
            sortGlyph?.let { glyph ->
                SignalText(text = glyph, role = Type.Micro, ink = Ink.Accent)
            }
        }
    }
}

@Composable
private fun <T> SignalTableReadyBody(
    columns: List<SignalColumn<T>>,
    rows: List<T>,
    rowKey: (T) -> Any,
    config: SignalTableConfig<T>,
    listState: LazyListState,
    reservedActionWidth: Dp,
) {
    if (rows.isEmpty()) {
        SignalEmptyState(title = "No rows", detail = "Nothing matches the current view.")
        return
    }
    val sorted = remember(rows, columns, config.sort) { sortTableRows(rows, columns, config.sort) }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .focusable()
            .onKeyEvent { event -> handleTableKey(event, sorted, rowKey, config) },
    ) {
        itemsIndexed(items = sorted, key = { _, item -> rowKey(item) }) { index, item ->
            val key = rowKey(item)
            SignalTableDataRow(
                index = index,
                itemKey = key,
                item = item,
                columns = columns,
                config = config,
                reservedActionWidth = reservedActionWidth,
            )
        }
    }
}

private fun <T> handleTableKey(
    event: KeyEvent,
    rows: List<T>,
    rowKey: (T) -> Any,
    config: SignalTableConfig<T>,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val delta = when (event.key) {
        Key.DirectionUp -> -1

        Key.DirectionDown -> 1

        Key.Enter -> {
            rows.firstOrNull { rowKey(it) == config.selectedKey }?.let { config.onActivate?.invoke(it) }
            return true
        }

        else -> return false
    }
    val nextIndex = nextTableSelectionIndex(rows, rowKey, config.selectedKey, delta) ?: return false
    val nextItem = rows[nextIndex]
    config.onSelectKey?.invoke(rowKey(nextItem), nextItem)
    return true
}

@Composable
private fun <T> SignalTableDataRow(
    index: Int,
    itemKey: Any,
    item: T,
    columns: List<SignalColumn<T>>,
    config: SignalTableConfig<T>,
    reservedActionWidth: Dp,
) {
    val isSelected = itemKey == config.selectedKey
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background = tableRowBackground(isSelected, hovered, index, config.rowStyle)
    val clickMod = tableRowClickModifier(itemKey, item, config)
    val colors = MachineSignal.colors
    val showDivider = config.rowStyle == SignalTableRowStyle.Dividers

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(config.rowHeight)
            .background(background)
            .drawBehind {
                drawTableRowDecorations(showDivider, isSelected, colors.lineSubtle, colors.controlAccent)
            }
            .hoverable(interaction)
            .semantics { selected = isSelected }
            .then(clickMod)
            .padding(horizontal = MachineSignal.Space.s2_5),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        columns.forEach { column -> SignalTableCellContainer(column = column, item = item) }
        if (reservedActionWidth > 0.dp) {
            SignalTableTrailingSlot(item, hovered || isSelected, reservedActionWidth, config.trailingActions)
        }
    }
}

@Composable
private fun tableRowBackground(
    isSelected: Boolean,
    hovered: Boolean,
    index: Int,
    rowStyle: SignalTableRowStyle,
): Color {
    val colors = MachineSignal.colors
    return when {
        isSelected -> colors.rowSelected
        hovered -> colors.rowHover
        rowStyle == SignalTableRowStyle.Zebra && index % 2 == 1 -> colors.surfaceAlt.copy(alpha = 0.35f)
        else -> Color.Transparent
    }
}

private fun <T> tableRowClickModifier(itemKey: Any, item: T, config: SignalTableConfig<T>): Modifier =
    if (config.onSelectKey != null || config.onActivate != null) {
        Modifier.pointerHoverIcon(PointerIcon.Hand).clickable {
            config.onSelectKey?.invoke(itemKey, item)
            config.onActivate?.invoke(item)
        }
    } else {
        Modifier
    }

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTableRowDecorations(
    showDivider: Boolean,
    isSelected: Boolean,
    dividerColor: Color,
    accentColor: Color,
) {
    if (showDivider) {
        val stroke = MachineSignal.Stroke.hairline.toPx()
        drawLine(dividerColor, Offset(0f, size.height), Offset(size.width, size.height), stroke)
    }
    if (isSelected) {
        val bar = 2.dp.toPx()
        drawLine(accentColor, Offset(bar / 2f, 0f), Offset(bar / 2f, size.height), bar)
    }
}

@Composable
private fun <T> SignalTableTrailingSlot(
    item: T,
    visible: Boolean,
    width: Dp,
    actions: (@Composable RowScope.(T) -> Unit)?,
) {
    Row(
        modifier = Modifier.width(width),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (visible) actions?.invoke(this, item)
    }
}

@Composable
private fun <T> RowScope.SignalTableCellContainer(column: SignalColumn<T>, item: T) {
    val alignment = resolveColumnAlignment(column)
    Box(modifier = columnModifier(column.width), contentAlignment = alignment) {
        if (column.numeric) {
            val baseStyle = LocalTextStyle.current
            val features = appendTabularFeatures(baseStyle.fontFeatureSettings)
            val tabularStyle = baseStyle.copy(fontFeatureSettings = features)
            CompositionLocalProvider(LocalTextStyle provides tabularStyle) {
                column.cell(item)
            }
        } else {
            column.cell(item)
        }
    }
}

@Composable
private fun SignalTableSkeletonBody(
    columns: List<SignalColumn<*>>,
    rowCount: Int,
    rowHeight: Dp,
    reservedActionWidth: Dp,
) {
    val colors = MachineSignal.colors
    Column(Modifier.fillMaxWidth()) {
        repeat(rowCount.coerceAtLeast(0)) { rowIndex ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(rowHeight)
                    .background(if (rowIndex % 2 == 1) colors.surfaceAlt.copy(alpha = 0.35f) else colors.surface)
                    .padding(horizontal = MachineSignal.Space.s2_5),
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                columns.forEachIndexed { colIndex, col ->
                    val fill = if ((rowIndex + colIndex) % 2 == 0) 0.72f else 0.46f
                    Box(modifier = columnModifier(col.width), contentAlignment = resolveColumnAlignment(col)) {
                        SignalSkeletonLine(widthFraction = fill, height = 11.dp)
                    }
                }
                if (reservedActionWidth > 0.dp) Spacer(Modifier.width(reservedActionWidth))
            }
        }
    }
}

private fun RowScope.columnModifier(width: SignalColumnWidth): Modifier = when (width) {
    is SignalColumnWidth.Fixed -> Modifier.width(width.width)
    is SignalColumnWidth.Weight -> Modifier.weight(width.weight.coerceAtLeast(0.1f)).widthIn(min = width.minWidth)
}

private fun resolveColumnAlignment(column: SignalColumn<*>): Alignment {
    val effective = if (column.numeric && column.align == SignalColumnAlign.Start) {
        SignalColumnAlign.End
    } else {
        column.align
    }
    return when (effective) {
        SignalColumnAlign.Start -> Alignment.CenterStart
        SignalColumnAlign.Center -> Alignment.Center
        SignalColumnAlign.End -> Alignment.CenterEnd
    }
}
