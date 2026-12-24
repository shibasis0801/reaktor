package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.color
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes

/** Optional platform clipboard callback for copyable atoms across Desktop, Web, and Mobile. */
val LocalSignalClipboard = staticCompositionLocalOf<((String) -> Unit)?> { null }

enum class SignalCodeWrapMode { Scroll, Wrap }

@Immutable
data class SignalKpiItem(
    val id: String,
    val label: String,
    val value: String,
    val delta: String? = null,
    val deltaTone: InkRole = Ink.Ok,
    val sparkline: List<Double> = emptyList(),
    val sparklineTone: InkRole = Ink.Accent,
)

@Immutable
data class SignalToolbarSegment(
    val id: String,
    val label: String,
    val count: Int? = null,
)

@Immutable
data class SignalToolbarConfig(
    val title: String = "",
    val subtitle: String = "",
    val segments: List<SignalToolbarSegment> = emptyList(),
    val selectedSegmentId: String? = null,
    val onSelectSegment: ((String) -> Unit)? = null,
    val searchQuery: String? = null,
    val searchPlaceholder: String = "Filter...",
    val onSearchChange: ((String) -> Unit)? = null,
)

@Composable
fun SignalStatusDot(
    tone: InkRole = Ink.Ok,
    modifier: Modifier = Modifier,
    size: Dp = MachineSignal.Dot.small,
) {
    Box(modifier.size(size).clip(CircleShape).background(tone.color))
}

@Composable
fun SignalPill(
    label: String,
    modifier: Modifier = Modifier,
    tone: InkRole = Ink.Muted,
    leadingDot: Boolean = false,
    mono: Boolean = false,
) {
    val colors = MachineSignal.colors
    val tint = tone.color
    val neutral = tone == Ink.Muted || tone == Ink.Text || tone == Ink.Unknown
    val fill = if (neutral) colors.raised else tint.copy(alpha = MachineSignal.Badge.alertAlpha)
    val border = if (neutral) colors.lineSubtle else tint.copy(alpha = MachineSignal.Badge.alertBorderAlpha)
    Row(
        modifier = modifier
            .height(20.dp)
            .clip(MachineSignal.shapes.tight)
            .background(fill)
            .border(MachineSignal.Stroke.hairline, border, MachineSignal.shapes.tight)
            .padding(horizontal = MachineSignal.Space.s1_5),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingDot) SignalStatusDot(tone = tone, size = 5.dp)
        SignalText(
            text = label,
            role = if (mono) Type.Data.code else Type.Data.strong,
            ink = if (neutral) Ink.Muted else tone,
            tabular = true,
        )
    }
}

@Composable
fun SignalMetricStrip(
    items: List<SignalKpiItem>,
    modifier: Modifier = Modifier,
    onSelect: ((SignalKpiItem) -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEach { item ->
            SignalKpiCard(
                item = item,
                modifier = Modifier.weight(1f),
                onClick = onSelect?.let { callback -> { callback(item) } },
            )
        }
    }
}

@Composable
fun SignalKpiCard(
    item: SignalKpiItem,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val interactive = hovered && onClick != null
    val clickMod = if (onClick != null) {
        Modifier.hoverable(interaction).pointerHoverIcon(PointerIcon.Hand).clickable(onClick = onClick)
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .height(KpiCardHeight)
            .clip(MachineSignal.shapes.control)
            .background(if (interactive) colors.raised else colors.card)
            .border(
                MachineSignal.Stroke.hairline,
                if (interactive) colors.line else colors.lineSubtle,
                MachineSignal.shapes.control,
            )
            .then(clickMod)
            .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2_5),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        KpiCardHeaderRow(item)
        KpiCardValueRow(item)
    }
}

@Composable
private fun KpiCardHeaderRow(item: SignalKpiItem) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(text = item.label, role = Type.Meta, ink = Ink.Muted, modifier = Modifier.weight(1f))
        item.delta?.let { delta -> SignalPill(label = delta, tone = item.deltaTone, mono = true) }
    }
}

@Composable
private fun KpiCardValueRow(item: SignalKpiItem) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        SignalText(
            text = item.value,
            role = Type.Title.strong,
            ink = Ink.Strong,
            tabular = true,
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.width(KpiSparkWidth).height(KpiSparkHeight)) {
            if (item.sparkline.isNotEmpty()) {
                SignalSparkline(
                    values = item.sparkline,
                    modifier = Modifier.matchParentSize(),
                    tone = item.sparklineTone,
                    fillArea = true,
                )
            }
        }
    }
}

@Composable
fun SignalToolbar(
    config: SignalToolbarConfig,
    modifier: Modifier = Modifier,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = MachineSignal.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(ToolbarHeight)
            .background(colors.surface)
            .drawBehind {
                val stroke = MachineSignal.Stroke.hairline.toPx()
                drawLine(colors.lineSubtle, Offset(0f, size.height), Offset(size.width, size.height), stroke)
            }
            .padding(horizontal = MachineSignal.Space.s3),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolbarHeading(config.title, config.subtitle)
        if (config.segments.isNotEmpty()) {
            SignalToolbarSegments(config.segments, config.selectedSegmentId, config.onSelectSegment)
        }
        Spacer(Modifier.weight(1f))
        if (config.searchQuery != null && config.onSearchChange != null) {
            SignalToolbarSearch(config.searchQuery, config.searchPlaceholder, config.onSearchChange)
        }
        if (actions != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    }
}

@Composable
private fun ToolbarHeading(title: String, subtitle: String) {
    if (title.isBlank()) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(text = title, role = Type.Title4.strong, ink = Ink.Strong)
        if (subtitle.isNotBlank()) {
            SignalText(text = subtitle, role = Type.Meta, ink = Ink.Muted)
        }
    }
}

@Composable
fun SignalCodeBlock(
    code: String,
    modifier: Modifier = Modifier,
    language: String = "",
    showLineNumbers: Boolean = true,
    initialWrapMode: SignalCodeWrapMode = SignalCodeWrapMode.Scroll,
    onCopy: ((String) -> Unit)? = null,
) {
    val colors = MachineSignal.colors
    var wrapMode by remember(initialWrapMode) { mutableStateOf(initialWrapMode) }
    val lines = remember(code) { code.split('\n') }
    val scrollMod = if (wrapMode == SignalCodeWrapMode.Scroll) {
        Modifier.horizontalScroll(rememberScrollState())
    } else {
        Modifier
    }
    val gutterWidth = if (lines.size >= 1000) 44.dp else 32.dp

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MachineSignal.shapes.control)
            .background(colors.canvas)
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control),
    ) {
        SignalCodeHeader(
            language = language,
            code = code,
            wrapMode = wrapMode,
            onToggleWrap = {
                wrapMode = if (wrapMode == SignalCodeWrapMode.Scroll) {
                    SignalCodeWrapMode.Wrap
                } else {
                    SignalCodeWrapMode.Scroll
                }
            },
            onCopy = onCopy,
        )
        Box(Modifier.fillMaxWidth().height(MachineSignal.Stroke.hairline).background(colors.lineSubtle))
        SelectionContainer {
            Column(
                modifier = Modifier.fillMaxWidth().then(scrollMod).padding(MachineSignal.Space.s2_5),
                verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_5),
            ) {
                lines.forEachIndexed { index, line ->
                    SignalCodeLine(
                        lineNumber = index + 1,
                        lineText = line,
                        showLineNumbers = showLineNumbers,
                        gutterWidth = gutterWidth,
                        softWrap = wrapMode == SignalCodeWrapMode.Wrap,
                    )
                }
            }
        }
    }
}

@Composable
private fun SignalCodeLine(
    lineNumber: Int,
    lineText: String,
    showLineNumbers: Boolean,
    gutterWidth: Dp,
    softWrap: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
        verticalAlignment = Alignment.Top,
    ) {
        if (showLineNumbers) {
            SignalText(
                text = lineNumber.toString(),
                role = Type.Data.code,
                ink = Ink.Unknown,
                tabular = true,
                align = TextAlign.End,
                modifier = Modifier.width(gutterWidth),
            )
        }
        BasicText(
            text = lineText.ifEmpty { " " },
            style = signalTextStyle(role = Type.Data.code, ink = Ink.Text, tabular = true),
            softWrap = softWrap,
            maxLines = if (softWrap) Int.MAX_VALUE else 1,
        )
    }
}

@Composable
fun SignalEmptyState(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    glyph: String = "◇",
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = MachineSignal.colors
    Box(
        modifier = modifier.fillMaxWidth().padding(MachineSignal.Space.s5),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(MachineSignal.shapes.control)
                    .background(colors.raised)
                    .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control),
                contentAlignment = Alignment.Center,
            ) {
                SignalText(text = glyph, role = Type.Title3, ink = Ink.Muted)
            }
            SignalText(text = title, role = Type.Title4.strong, ink = Ink.Strong, align = TextAlign.Center)
            BasicText(
                text = detail,
                style = signalTextStyle(role = Type.Meta, ink = Ink.Muted, align = TextAlign.Center),
                maxLines = 2,
            )
            if (actionLabel != null && onAction != null) {
                EmptyStateActionButton(label = actionLabel, onClick = onAction)
            }
        }
    }
}

@Composable
private fun EmptyStateActionButton(label: String, onClick: () -> Unit) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        modifier = Modifier
            .padding(top = MachineSignal.Space.s1)
            .height(28.dp)
            .clip(MachineSignal.shapes.control)
            .background(if (hovered) colors.accentHover else colors.accent)
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = MachineSignal.Space.s3),
        contentAlignment = Alignment.Center,
    ) {
        SignalText(text = label, role = Type.Label.strong, ink = Ink.OnAccent)
    }
}

@Composable
fun SignalSkeletonLine(
    modifier: Modifier = Modifier,
    widthFraction: Float = 1f,
    height: Dp = 12.dp,
) {
    Box(
        modifier = modifier
            .fillMaxWidth(widthFraction.coerceIn(0.05f, 1f))
            .height(height)
            .clip(MachineSignal.shapes.tight)
            .background(MachineSignal.colors.raised),
    )
}

@Composable
fun SignalSkeletonCard(
    modifier: Modifier = Modifier,
    height: Dp = KpiCardHeight,
) {
    val colors = MachineSignal.colors
    Column(
        modifier = modifier
            .height(height)
            .clip(MachineSignal.shapes.control)
            .background(colors.card)
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control)
            .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2_5),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        SignalSkeletonLine(widthFraction = 0.45f, height = 10.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            SignalSkeletonLine(widthFraction = 0.52f, height = 22.dp, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(MachineSignal.Space.s3))
            SignalSkeletonLine(height = KpiSparkHeight, modifier = Modifier.width(KpiSparkWidth))
        }
    }
}

@Composable
fun SignalSkeletonTable(
    columnFractions: List<Float>,
    modifier: Modifier = Modifier,
    rows: Int = 8,
    rowHeight: Dp = 32.dp,
    headerHeight: Dp = 30.dp,
) {
    val colors = MachineSignal.colors
    val weights = columnFractions.ifEmpty { listOf(0.35f, 0.25f, 0.2f, 0.2f) }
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
                .padding(horizontal = MachineSignal.Space.s3),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            weights.forEach { weight ->
                Box(Modifier.weight(weight.coerceAtLeast(0.05f))) {
                    SignalSkeletonLine(widthFraction = 0.55f, height = 10.dp)
                }
            }
        }
        repeat(rows.coerceAtLeast(0)) { index ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(rowHeight)
                    .background(if (index % 2 == 1) colors.surfaceAlt.copy(alpha = 0.35f) else colors.surface)
                    .padding(horizontal = MachineSignal.Space.s3),
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                weights.forEachIndexed { colIndex, weight ->
                    val barFill = if ((index + colIndex) % 2 == 0) 0.72f else 0.48f
                    Box(Modifier.weight(weight.coerceAtLeast(0.05f))) {
                        SignalSkeletonLine(widthFraction = barFill, height = 11.dp)
                    }
                }
            }
        }
    }
}

private val KpiCardHeight = 88.dp
private val KpiSparkWidth = 68.dp
private val KpiSparkHeight = 24.dp
private val ToolbarHeight = 38.dp
