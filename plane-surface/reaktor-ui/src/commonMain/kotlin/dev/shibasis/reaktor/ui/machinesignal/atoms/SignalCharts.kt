package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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

@Composable
fun SignalSparkline(
    values: List<Double>,
    modifier: Modifier = Modifier,
    tone: InkRole = Ink.Accent,
    fillArea: Boolean = true,
) {
    val lineColor = tone.color
    val range = remember(values) { computeChartRange(values, includeZero = false, tickCount = 2) }
    val normalized = remember(values, range) { normalizeSeries(values, range) }
    Canvas(modifier.height(24.dp)) {
        if (normalized.isEmpty()) return@Canvas
        val pad = 2.dp.toPx()
        val plotWidth = (size.width - pad * 2f).coerceAtLeast(1f)
        val plotHeight = (size.height - pad * 2f).coerceAtLeast(1f)
        val plot = SignalChartPlotRect(pad, pad, plotWidth, plotHeight)
        val points = seriesPointsForPlot(normalized, plot)
        drawSmoothSeries(points, plot.bottom, lineColor, fillArea, strokeWidthPx = 1.6.dp.toPx())
        points.lastOrNull()?.let { end -> drawCircle(lineColor, radius = 2.4.dp.toPx(), center = end) }
    }
}

@Composable
fun SignalAreaChart(
    series: List<SignalChartSeries>,
    xLabels: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    yFormatter: (Double) -> String = ::formatCompactNumber,
    chartHeight: Dp = 180.dp,
) {
    val palette = series.map { it.ink.color }
    val allValues = remember(series) { series.flatMap { it.resolvedValues().filterNotNull() } }
    val maxCount = remember(series) { series.maxOfOrNull { it.resolvedValues().size } ?: 0 }
    val range = remember(allValues) { computeChartRange(allValues, includeZero = true, tickCount = 4) }
    val normalized = remember(series, range) { series.map { normalizeNullableSeries(it.resolvedValues(), range) } }
    var hoveredIndex by remember { mutableStateOf<Int?>(null) }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
        if (series.size > 1) SignalChartLegendStrip(entries = series.map { it.label to it.ink })
        Row(
            modifier = Modifier.fillMaxWidth().height(chartHeight),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        ) {
            SignalChartYAxis(range.ticks, yFormatter, Modifier.width(YAxisWidth).fillMaxHeight())
            Box(Modifier.weight(1f).fillMaxHeight()) {
                AreaChartCanvas(normalized, palette, range.ticks.size, hoveredIndex, maxCount) { hoveredIndex = it }
                AreaHoverOverlay(series, xLabels, hoveredIndex, maxCount, yFormatter)
            }
        }
        if (xLabels.isNotEmpty()) {
            SignalChartXAxis(xLabels, Modifier.padding(start = YAxisWidth + MachineSignal.Space.s2))
        }
    }
}

@Composable
private fun BoxScope.AreaHoverOverlay(
    series: List<SignalChartSeries>,
    xLabels: List<String>,
    hoveredIndex: Int?,
    maxCount: Int,
    yFormatter: (Double) -> String,
) {
    val index = hoveredIndex ?: return
    val rows = series.mapNotNull { entry ->
        entry.resolvedValues().getOrNull(index)
            ?.takeIf { it.isFinite() }
            ?.let { value -> SignalTooltipRow(entry.label, yFormatter(value), entry.ink) }
    }
    if (rows.isEmpty()) return
    val alignEnd = maxCount > 1 && index >= maxCount / 2
    SignalChartTooltipCard(
        title = xLabels.getOrNull(index).orEmpty(),
        rows = rows,
        modifier = Modifier
            .align(if (alignEnd) Alignment.TopStart else Alignment.TopEnd)
            .padding(MachineSignal.Space.s1_5),
    )
}

@Composable
fun SignalBarChart(
    bars: List<SignalBarGroup>,
    modifier: Modifier = Modifier,
    layout: SignalBarLayout = SignalBarLayout.Grouped,
    yFormatter: (Double) -> String = ::formatCompactNumber,
    chartHeight: Dp = 180.dp,
) {
    val totals = remember(bars, layout) {
        when (layout) {
            SignalBarLayout.Grouped -> bars.flatMap { group -> group.segments.map { it.value } }
            SignalBarLayout.Stacked -> bars.map { group -> group.segments.sumOf { maxOf(0.0, it.value) } }
        }
    }
    val range = remember(totals) { computeChartRange(totals, includeZero = true, tickCount = 4) }
    val segmentColors = bars.map { group -> group.segments.map { it.ink.color } }
    var hoveredGroup by remember { mutableStateOf<Int?>(null) }
    val legend = remember(bars) { bars.firstOrNull()?.segments?.map { it.label to it.ink }.orEmpty() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
        if (legend.size > 1) SignalChartLegendStrip(entries = legend)
        Row(
            modifier = Modifier.fillMaxWidth().height(chartHeight),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        ) {
            SignalChartYAxis(range.ticks, yFormatter, Modifier.width(YAxisWidth).fillMaxHeight())
            Box(Modifier.weight(1f).fillMaxHeight()) {
                BarChartCanvas(bars, segmentColors, range, layout, hoveredGroup) { hoveredGroup = it }
                BarHoverOverlay(bars, hoveredGroup, yFormatter)
            }
        }
        SignalChartXAxis(bars.map { it.label }, Modifier.padding(start = YAxisWidth + MachineSignal.Space.s2))
    }
}

@Composable
private fun BoxScope.BarHoverOverlay(
    bars: List<SignalBarGroup>,
    hoveredGroup: Int?,
    yFormatter: (Double) -> String,
) {
    val index = hoveredGroup ?: return
    val group = bars.getOrNull(index) ?: return
    val rows = group.segments.map { SignalTooltipRow(it.label, yFormatter(it.value), it.ink) }
    val alignEnd = bars.size > 1 && index >= bars.size / 2
    SignalChartTooltipCard(
        title = group.label,
        rows = rows,
        modifier = Modifier
            .align(if (alignEnd) Alignment.TopStart else Alignment.TopEnd)
            .padding(MachineSignal.Space.s1_5),
    )
}

@Composable
fun SignalHorizontalBars(
    items: List<SignalHorizontalBarItem>,
    modifier: Modifier = Modifier,
    maxItems: Int = 8,
    onSelect: ((SignalHorizontalBarItem) -> Unit)? = null,
) {
    val shown = remember(items, maxItems) { items.take(maxItems.coerceAtLeast(1)) }
    val peak = remember(shown) { shown.maxOfOrNull { maxOf(0.0, it.value) }?.coerceAtLeast(1e-9) ?: 1.0 }
    if (shown.isEmpty()) {
        SignalEmptyState(title = "No breakdown", detail = "No measurements recorded.", modifier = modifier)
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
        shown.forEach { item ->
            val fraction = (maxOf(0.0, item.value) / peak).toFloat().coerceIn(0f, 1f)
            HorizontalBarRow(item = item, fraction = fraction, onSelect = onSelect)
        }
    }
}

@Composable
private fun HorizontalBarRow(
    item: SignalHorizontalBarItem,
    fraction: Float,
    onSelect: ((SignalHorizontalBarItem) -> Unit)?,
) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val clickMod = if (onSelect != null) {
        Modifier.hoverable(interaction).pointerHoverIcon(PointerIcon.Hand).clickable { onSelect(item) }
    } else {
        Modifier
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(HorizontalBarRowHeight)
            .clip(MachineSignal.shapes.tight)
            .background(if (hovered && onSelect != null) colors.rowHover else Color.Transparent)
            .then(clickMod)
            .padding(horizontal = MachineSignal.Space.s1_5),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SignalText(text = item.label, role = Type.Label, ink = Ink.Text, modifier = Modifier.weight(1f))
            SignalText(text = item.displayValue, role = Type.Data.strong.code, ink = Ink.Strong, tabular = true)
            if (item.shareLabel.isNotBlank()) {
                SignalText(
                    text = item.shareLabel,
                    role = Type.Data.code,
                    ink = Ink.Muted,
                    tabular = true,
                    modifier = Modifier.width(42.dp),
                    align = TextAlign.End,
                )
            }
        }
        Spacer(Modifier.height(MachineSignal.Space.s1))
        Box(Modifier.fillMaxWidth().height(6.dp).clip(MachineSignal.shapes.pill).background(colors.raised)) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(item.ink.color, MachineSignal.shapes.pill))
        }
    }
}

@Composable
fun SignalDonutGauge(
    segments: List<SignalDonutSegment>,
    centerValue: String,
    centerLabel: String,
    modifier: Modifier = Modifier,
    ringSize: Dp = 112.dp,
) {
    val colors = MachineSignal.colors
    val fractions = remember(segments) { computeDonutFractions(segments) }
    val palette = segments.map { it.ink.color }
    var hoveredIndex by remember { mutableStateOf<Int?>(null) }
    val activeSegment = hoveredIndex?.let { segments.getOrNull(it) }
    val shownValue = activeSegment?.let { formatCompactNumber(it.value) } ?: centerValue
    val shownLabel = activeSegment?.label ?: centerLabel

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
            DonutRingCanvas(fractions, palette, hoveredIndex, colors.raised) { hoveredIndex = it }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                SignalText(text = shownValue, role = Type.Title3.strong, ink = Ink.Strong, tabular = true)
                SignalText(text = shownLabel, role = Type.Micro, ink = Ink.Muted)
            }
        }
        DonutLegendList(segments, fractions, palette, hoveredIndex, Modifier.weight(1f))
    }
}

@Composable
private fun DonutLegendList(
    segments: List<SignalDonutSegment>,
    fractions: List<Float>,
    palette: List<Color>,
    hoveredIndex: Int?,
    modifier: Modifier,
) {
    val percentages = remember(fractions) { computeDonutPercentages(fractions) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5)) {
        segments.forEachIndexed { idx, segment ->
            val pct = percentages.getOrElse(idx) { 0 }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(palette[idx]))
                    SignalText(
                        text = segment.label,
                        role = Type.Meta,
                        ink = if (hoveredIndex == idx) Ink.Strong else Ink.Text,
                    )
                }
                SignalText(text = "$pct%", role = Type.Data.code, ink = Ink.Muted, tabular = true)
            }
        }
    }
}

@Composable
fun SignalWaterfallBar(
    spans: List<SignalWaterfallSpan>,
    totalDurationMs: Double,
    modifier: Modifier = Modifier,
    selectedId: String? = null,
    onSelect: ((SignalWaterfallSpan) -> Unit)? = null,
) {
    val colors = MachineSignal.colors
    val normalized = remember(spans, totalDurationMs) { computeWaterfallSpans(spans, totalDurationMs) }
    val effectiveTotal = remember(spans, totalDurationMs) {
        if (totalDurationMs > 0.0) totalDurationMs else spans.maxOfOrNull { it.startMs + it.durationMs } ?: 0.0
    }
    if (spans.isEmpty()) {
        SignalEmptyState(title = "No trace spans", detail = "No timing spans captured.", modifier = modifier)
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1)) {
        WaterfallRuler(totalDurationMs = effectiveTotal)
        spans.forEachIndexed { index, span ->
            WaterfallSpanRow(
                span = span,
                geometry = normalized[index],
                isSelected = span.id == selectedId,
                gridColor = colors.lineSubtle,
                onSelect = onSelect,
            )
        }
    }
}

@Composable
private fun WaterfallRuler(totalDurationMs: Double) {
    Row(
        modifier = Modifier.fillMaxWidth().height(18.dp).padding(horizontal = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(
            text = "Span",
            role = Type.Micro.strong,
            ink = Ink.Unknown,
            modifier = Modifier.width(WaterfallLabelWidth),
        )
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf(0.0, 0.25, 0.5, 0.75, 1.0).forEach { fraction ->
                SignalText(
                    text = formatDurationMs(totalDurationMs * fraction),
                    role = Type.Micro.code,
                    ink = Ink.Unknown,
                    tabular = true,
                )
            }
        }
        SignalText(
            text = "Duration",
            role = Type.Micro.strong,
            ink = Ink.Unknown,
            modifier = Modifier.width(WaterfallDurationWidth),
            align = TextAlign.End,
        )
    }
}

@Composable
private fun WaterfallSpanRow(
    span: SignalWaterfallSpan,
    geometry: SignalNormalizedSpan,
    isSelected: Boolean,
    gridColor: Color,
    onSelect: ((SignalWaterfallSpan) -> Unit)?,
) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background = when {
        isSelected -> colors.rowSelected
        hovered -> colors.rowHover
        else -> Color.Transparent
    }
    val clickMod = if (onSelect != null) {
        Modifier.pointerHoverIcon(PointerIcon.Hand).clickable { onSelect(span) }
    } else {
        Modifier
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp)
            .clip(MachineSignal.shapes.tight)
            .background(background)
            .hoverable(interaction)
            .then(clickMod)
            .padding(horizontal = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(
            text = span.label,
            role = if (isSelected) Type.Label.strong else Type.Label,
            ink = if (isSelected) Ink.Strong else Ink.Text,
            modifier = Modifier.width(WaterfallLabelWidth),
        )
        WaterfallSpanTrack(geometry, span.ink.color, gridColor, Modifier.weight(1f))
        SignalText(
            text = formatDurationMs(span.durationMs),
            role = Type.Data.code,
            ink = Ink.Muted,
            tabular = true,
            align = TextAlign.End,
            modifier = Modifier.width(WaterfallDurationWidth),
        )
    }
}

@Composable
private fun WaterfallSpanTrack(
    geometry: SignalNormalizedSpan,
    barColor: Color,
    gridColor: Color,
    modifier: Modifier,
) {
    Canvas(modifier.height(14.dp)) {
        for (tick in 1..3) {
            val x = size.width * tick / 4f
            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), MachineSignal.Stroke.hairline.toPx())
        }
        val barLeft = geometry.startFraction * size.width
        val barWidth = (geometry.widthFraction * size.width).coerceAtLeast(3.dp.toPx())
        val barHeight = 8.dp.toPx()
        val radius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
        val topLeft = Offset(barLeft, (size.height - barHeight) * 0.5f)
        drawRoundRect(barColor, topLeft, Size(barWidth, barHeight), radius)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignalChartLegendStrip(
    entries: List<Pair<String, InkRole>>,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
        verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1),
    ) {
        entries.forEach { (label, ink) ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(MachineSignal.ChartLegend.swatchSize).clip(CircleShape).background(ink.color))
                SignalText(text = label, role = Type.Meta, ink = Ink.Muted)
            }
        }
    }
}

@Composable
private fun SignalChartYAxis(
    ticks: List<Double>,
    formatter: (Double) -> String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
        ticks.asReversed().forEach { tick ->
            SignalText(text = formatter(tick), role = Type.Micro.code, ink = Ink.Unknown, tabular = true)
        }
    }
}

@Composable
private fun SignalChartXAxis(labels: List<String>, modifier: Modifier = Modifier) {
    if (labels.isEmpty()) return
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        sampleAxisLabels(labels, maxLabels = 6).forEach { label ->
            SignalText(text = label, role = Type.Micro.code, ink = Ink.Unknown, tabular = true)
        }
    }
}

private fun sampleAxisLabels(labels: List<String>, maxLabels: Int): List<String> {
    if (labels.size <= maxLabels) return labels
    val step = labels.lastIndex.toDouble() / (maxLabels - 1)
    return List(maxLabels) { index -> labels[(index * step).toInt().coerceIn(0, labels.lastIndex)] }
}

private val YAxisWidth = 44.dp
private val HorizontalBarRowHeight = 36.dp
private val WaterfallLabelWidth = 164.dp
private val WaterfallDurationWidth = 68.dp
