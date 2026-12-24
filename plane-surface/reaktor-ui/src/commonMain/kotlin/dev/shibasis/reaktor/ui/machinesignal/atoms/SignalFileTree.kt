package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes

/**
 * Virtualized hierarchical file and resource tree with indent guides, keyboard navigation,
 * filter highlighting, and fixed row height for zero layout shift.
 */
@Composable
fun <T> SignalFileTree(
    state: SignalTreeState<T>,
    onStateChange: (SignalTreeState<T>) -> Unit,
    modifier: Modifier = Modifier,
    config: SignalTreeConfig<T> = SignalTreeConfig(),
    listState: LazyListState = rememberLazyListState(),
) {
    val rows = remember(state.roots, state.expandedIds, state.filterQuery) { state.visibleRows }
    if (rows.isEmpty()) {
        SignalEmptyState(
            title = config.emptyTitle,
            detail = config.emptyDetail,
            modifier = modifier,
        )
        return
    }
    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .focusable()
            .onKeyEvent { event -> handleTreeKey(event, state, onStateChange, config.onActivate) },
    ) {
        items(items = rows, key = { row -> row.node.id }) { row ->
            SignalTreeRowItem(
                row = row,
                isSelected = row.node.id == state.selectedId,
                filterQuery = state.filterQuery.trim(),
                config = config,
                onClick = { handleRowClick(row, state, onStateChange, config.onActivate) },
                onToggle = { onStateChange(state.toggleExpanded(row.node.id)) },
            )
        }
    }
}

private fun <T> handleRowClick(
    row: SignalTreeRow<T>,
    state: SignalTreeState<T>,
    onStateChange: (SignalTreeState<T>) -> Unit,
    onActivate: ((SignalTreeNode<T>) -> Unit)?,
) {
    val selected = state.select(row.node.id)
    val next = if (row.hasChildren) selected.toggleExpanded(row.node.id) else selected
    onStateChange(next)
    onActivate?.invoke(row.node)
}

private fun <T> handleTreeKey(
    event: KeyEvent,
    state: SignalTreeState<T>,
    onStateChange: (SignalTreeState<T>) -> Unit,
    onActivate: ((SignalTreeNode<T>) -> Unit)?,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val action = when (event.key) {
        Key.DirectionUp -> SignalTreeKeyAction.MoveUp
        Key.DirectionDown -> SignalTreeKeyAction.MoveDown
        Key.DirectionRight -> SignalTreeKeyAction.ExpandOrChild
        Key.DirectionLeft -> SignalTreeKeyAction.CollapseOrParent
        Key.Enter, Key.Spacebar -> SignalTreeKeyAction.Activate
        else -> return false
    }
    val next = state.onKeyAction(action)
    onStateChange(next)
    if (action == SignalTreeKeyAction.Activate) {
        next.visibleRows.firstOrNull { it.node.id == next.selectedId }?.let { onActivate?.invoke(it.node) }
    }
    return true
}

@Composable
private fun <T> SignalTreeRowItem(
    row: SignalTreeRow<T>,
    isSelected: Boolean,
    filterQuery: String,
    config: SignalTreeConfig<T>,
    onClick: () -> Unit,
    onToggle: () -> Unit,
) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background = when {
        isSelected -> colors.rowSelected
        hovered -> colors.rowHover
        else -> Color.Transparent
    }
    val guideColor = if (isSelected) colors.line else colors.lineSubtle
    val leadingInset = MachineSignal.Space.s2 + config.indentStep * row.depth

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(config.rowHeight)
            .padding(horizontal = MachineSignal.Space.s1)
            .clip(MachineSignal.shapes.tight)
            .background(background)
            .drawBehind {
                if (config.showIndentGuides && row.depth > 0) {
                    drawIndentGuides(row.depth, config.indentStep, guideColor)
                }
                if (isSelected) {
                    drawSelectedMarker(colors.controlAccent)
                }
            }
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics { selected = isSelected }
            .clickable(onClick = onClick)
            .padding(start = leadingInset, end = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TreeDisclosureSlot(row = row, onToggle = onToggle)
        TreeIconSlot(row = row, iconSlot = config.iconSlot)
        TreeLabel(row = row, isSelected = isSelected, filterQuery = filterQuery, modifier = Modifier.weight(1f))
        TreeTrailingSlot(row = row, trailingSlot = config.trailingSlot)
    }
}

@Composable
private fun <T> TreeDisclosureSlot(row: SignalTreeRow<T>, onToggle: () -> Unit) {
    val tint = if (row.expanded) MachineSignal.colors.text else MachineSignal.colors.textMuted
    Box(
        modifier = Modifier
            .size(16.dp)
            .then(if (row.hasChildren) Modifier.clickable(onClick = onToggle) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (row.hasChildren) {
            SignalChevron(expanded = row.expanded, tint = tint, size = 10.dp)
        }
    }
}

@Composable
private fun <T> TreeIconSlot(row: SignalTreeRow<T>, iconSlot: (@Composable (SignalTreeRow<T>) -> Unit)?) {
    if (iconSlot != null) {
        iconSlot(row)
        return
    }
    val glyph = row.node.glyph ?: return
    Box(Modifier.width(14.dp), contentAlignment = Alignment.Center) {
        SignalText(text = glyph, role = Type.Data.code, ink = row.node.glyphInk)
    }
}

@Composable
private fun <T> TreeLabel(
    row: SignalTreeRow<T>,
    isSelected: Boolean,
    filterQuery: String,
    modifier: Modifier,
) {
    val colors = MachineSignal.colors
    val style = signalTextStyle(
        role = if (isSelected) Type.Label.strong else Type.Label,
        ink = if (isSelected) Ink.Strong else Ink.Text,
    )
    if (filterQuery.isNotEmpty() && row.matchedQuery) {
        val annotated = remember(row.node.label, filterQuery, colors.accentText, colors.accentSoft) {
            highlightTreeMatch(row.node.label, filterQuery, colors.accentText, colors.accentSoft)
        }
        BasicText(text = annotated, modifier = modifier, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
    } else {
        BasicText(
            text = row.node.label,
            modifier = modifier,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun <T> TreeTrailingSlot(row: SignalTreeRow<T>, trailingSlot: (@Composable (SignalTreeRow<T>) -> Unit)?) {
    if (trailingSlot != null) {
        trailingSlot(row)
        return
    }
    val badge = row.node.badge ?: return
    SignalText(text = badge, role = Type.Data.code, ink = row.node.badgeInk, tabular = true)
}

private fun highlightTreeMatch(
    label: String,
    query: String,
    highlightText: Color,
    highlightFill: Color,
): AnnotatedString = buildAnnotatedString {
    append(label)
    var index = label.indexOf(query, ignoreCase = true)
    while (index >= 0) {
        addStyle(
            style = SpanStyle(
                color = highlightText,
                background = highlightFill,
                fontWeight = FontWeight.SemiBold,
            ),
            start = index,
            end = index + query.length,
        )
        index = label.indexOf(query, startIndex = index + query.length, ignoreCase = true)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawIndentGuides(
    depth: Int,
    indentStep: Dp,
    guideColor: Color,
) {
    val stepPx = indentStep.toPx()
    val startPx = MachineSignal.Space.s2.toPx() + 8.dp.toPx()
    val strokePx = MachineSignal.Stroke.hairline.toPx()
    for (level in 0 until depth) {
        val x = startPx + level * stepPx
        drawLine(color = guideColor, start = Offset(x, 0f), end = Offset(x, size.height), strokeWidth = strokePx)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSelectedMarker(accent: Color) {
    val barWidth = 2.dp.toPx()
    val inset = 4.dp.toPx()
    drawLine(
        color = accent,
        start = Offset(barWidth / 2f, inset),
        end = Offset(barWidth / 2f, size.height - inset),
        strokeWidth = barWidth,
    )
}
