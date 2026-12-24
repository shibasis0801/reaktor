package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.color
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes

@Immutable
internal data class SignalTooltipRow(
    val label: String,
    val value: String,
    val ink: InkRole,
)

@Immutable
internal data class SignalChartPlotRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val bottom: Float get() = top + height
    val right: Float get() = left + width
}

@Immutable
internal data class BarGroupDrawSpec(
    val group: SignalBarGroup,
    val palette: List<Color>,
    val range: SignalValueRange,
    val layout: SignalBarLayout,
    val left: Float,
    val width: Float,
    val plot: SignalChartPlotRect,
    val active: Boolean,
)

@Immutable
private data class DonutRingGeometry(
    val topLeft: Offset,
    val arcSize: Size,
    val strokePx: Float,
)

internal fun Modifier.chartPointerHover(
    key: Any?,
    onMove: Density.(Offset, IntSize) -> Unit,
    onExit: () -> Unit,
): Modifier = pointerInput(key) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            when (event.type) {
                PointerEventType.Enter, PointerEventType.Move -> {
                    event.changes.firstOrNull()?.let { this@pointerInput.onMove(it.position, size) }
                }

                PointerEventType.Exit -> onExit()

                else -> Unit
            }
        }
    }
}

internal fun DrawScope.drawHorizontalGrid(
    plot: SignalChartPlotRect,
    tickCount: Int,
    gridColor: Color,
) {
    val steps = (tickCount - 1).coerceAtLeast(1)
    val stroke = MachineSignal.Stroke.hairline.toPx()
    for (index in 0..steps) {
        val y = plot.bottom - (index.toFloat() / steps) * plot.height
        drawLine(gridColor, Offset(plot.left, y), Offset(plot.right, y), stroke)
    }
}

internal fun DrawScope.drawSmoothSeries(
    points: List<Offset>,
    baselineY: Float,
    lineColor: Color,
    fillArea: Boolean,
    strokeWidthPx: Float,
) {
    if (points.isEmpty()) return
    if (points.size == 1) {
        drawCircle(color = lineColor, radius = strokeWidthPx * 1.6f, center = points.first())
        return
    }
    val linePath = buildSmoothCurvePath(points)
    if (fillArea) {
        val areaPath = Path().apply {
            addPath(linePath)
            lineTo(points.last().x, baselineY)
            lineTo(points.first().x, baselineY)
            close()
        }
        drawPath(
            path = areaPath,
            brush = Brush.verticalGradient(
                colors = listOf(lineColor.copy(alpha = 0.24f), lineColor.copy(alpha = 0.0f)),
                startY = points.minOf { it.y },
                endY = baselineY,
            ),
        )
    }
    drawPath(linePath, lineColor, style = Stroke(strokeWidthPx, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

internal fun buildSmoothCurvePath(points: List<Offset>): Path = Path().apply {
    moveTo(points.first().x, points.first().y)
    for (i in 0 until points.lastIndex) {
        val current = points[i]
        val next = points[i + 1]
        val controlX = (current.x + next.x) * 0.5f
        cubicTo(controlX, current.y, controlX, next.y, next.x, next.y)
    }
}

internal fun seriesPointsForPlot(normalized: List<Float>, plot: SignalChartPlotRect): List<Offset> {
    if (normalized.isEmpty()) return emptyList()
    if (normalized.size == 1) {
        return listOf(Offset(plot.left + plot.width * 0.5f, plot.bottom - normalized.first() * plot.height))
    }
    val stepX = plot.width / normalized.lastIndex
    return normalized.mapIndexed { index, value ->
        Offset(plot.left + index * stepX, plot.bottom - value * plot.height)
    }
}

internal fun seriesPointsForPlotNullable(normalized: List<Float?>, plot: SignalChartPlotRect): List<Offset?> {
    if (normalized.isEmpty()) return emptyList()
    if (normalized.size == 1) {
        val v = normalized.first() ?: return listOf(null)
        return listOf(Offset(plot.left + plot.width * 0.5f, plot.bottom - v * plot.height))
    }
    val stepX = plot.width / normalized.lastIndex
    return normalized.mapIndexed { index, value ->
        value?.let { Offset(plot.left + index * stepX, plot.bottom - it * plot.height) }
    }
}

private fun contiguousRuns(points: List<Offset?>): List<List<Offset>> {
    val runs = mutableListOf<List<Offset>>()
    var current = mutableListOf<Offset>()
    for (pt in points) {
        if (pt != null) {
            current += pt
        } else if (current.isNotEmpty()) {
            runs += current
            current = mutableListOf()
        }
    }
    if (current.isNotEmpty()) runs += current
    return runs
}

@Composable
internal fun AreaChartCanvas(
    normalized: List<List<Float?>>,
    palette: List<Color>,
    tickCount: Int,
    hoveredIndex: Int?,
    maxCount: Int,
    onHover: (Int?) -> Unit,
) {
    val colors = MachineSignal.colors
    Canvas(
        Modifier.fillMaxSize().chartPointerHover(
            key = maxCount,
            onMove = { pos, bounds ->
                val pad = 4.dp.toPx()
                val plotWidth = (bounds.width - pad * 2f).coerceAtLeast(1f)
                onHover(nearestBucketIndex(pos.x, pad, plotWidth, maxCount))
            },
            onExit = { onHover(null) },
        ),
    ) {
        val pad = 4.dp.toPx()
        val width = (size.width - pad * 2f).coerceAtLeast(1f)
        val height = (size.height - pad * 2f).coerceAtLeast(1f)
        val plot = SignalChartPlotRect(pad, pad, width, height)
        drawHorizontalGrid(plot, tickCount, colors.lineSubtle)
        normalized.forEachIndexed { idx, pointsNorm ->
            val color = palette.getOrElse(idx) { colors.accent }
            val pts = seriesPointsForPlotNullable(pointsNorm, plot)
            contiguousRuns(pts).forEach { segment ->
                drawSmoothSeries(segment, plot.bottom, color, fillArea = true, strokeWidthPx = 2.dp.toPx())
            }
            drawHoverPointNullable(pts, hoveredIndex, color, colors.canvas)
        }
        drawHoverCrosshair(plot, hoveredIndex, maxCount, colors.lineStrong)
    }
}

private fun DrawScope.drawHoverPointNullable(
    points: List<Offset?>,
    hoveredIndex: Int?,
    color: Color,
    ringColor: Color,
) {
    val point = hoveredIndex?.let { points.getOrNull(it) } ?: return
    drawCircle(color = ringColor, radius = 5.dp.toPx(), center = point)
    drawCircle(color = color, radius = 3.5.dp.toPx(), center = point)
}

private fun DrawScope.drawHoverCrosshair(
    plot: SignalChartPlotRect,
    hoveredIndex: Int?,
    maxCount: Int,
    lineColor: Color,
) {
    val hover = hoveredIndex ?: return
    val x = if (maxCount <= 1) {
        plot.left + plot.width * 0.5f
    } else {
        plot.left + (hover.toFloat() / (maxCount - 1)) * plot.width
    }
    drawLine(lineColor, Offset(x, plot.top), Offset(x, plot.bottom), MachineSignal.Stroke.hairline.toPx())
}

@Composable
internal fun BarChartCanvas(
    bars: List<SignalBarGroup>,
    segmentColors: List<List<Color>>,
    range: SignalValueRange,
    layout: SignalBarLayout,
    hoveredGroup: Int?,
    onHover: (Int?) -> Unit,
) {
    val colors = MachineSignal.colors
    Canvas(
        Modifier.fillMaxSize().chartPointerHover(
            key = bars.size,
            onMove = { pos, bounds ->
                val pad = 4.dp.toPx()
                val plotWidth = (bounds.width - pad * 2f).coerceAtLeast(1f)
                onHover(barGroupIndexAt(pos.x, pad, plotWidth, bars.size))
            },
            onExit = { onHover(null) },
        ),
    ) {
        val pad = 4.dp.toPx()
        val width = (size.width - pad * 2f).coerceAtLeast(1f)
        val height = (size.height - pad * 2f).coerceAtLeast(1f)
        val plot = SignalChartPlotRect(pad, pad, width, height)
        drawHorizontalGrid(plot, range.ticks.size, colors.lineSubtle)
        if (bars.isEmpty()) return@Canvas
        val slotWidth = plot.width / bars.size
        hoveredGroup?.let { hover ->
            val bandLeft = plot.left + hover * slotWidth
            drawRect(colors.rowHover.copy(alpha = 0.55f), Offset(bandLeft, plot.top), Size(slotWidth, plot.height))
        }
        bars.forEachIndexed { groupIdx, group ->
            val spec = BarGroupDrawSpec(
                group = group,
                palette = segmentColors.getOrElse(groupIdx) { emptyList() },
                range = range,
                layout = layout,
                left = plot.left + groupIdx * slotWidth + slotWidth * 0.16f,
                width = slotWidth * 0.68f,
                plot = plot,
                active = hoveredGroup == null || hoveredGroup == groupIdx,
            )
            drawBarGroup(spec)
        }
    }
}

private fun DrawScope.drawBarGroup(spec: BarGroupDrawSpec) {
    if (spec.group.segments.isEmpty()) return
    val radius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
    val alpha = if (spec.active) 1f else 0.55f
    if (spec.layout == SignalBarLayout.Grouped) {
        drawGroupedBars(spec, radius, alpha)
    } else {
        drawStackedBars(spec, radius, alpha)
    }
}

private fun DrawScope.drawGroupedBars(spec: BarGroupDrawSpec, radius: CornerRadius, alpha: Float) {
    val segments = spec.group.segments
    val gap = 2.dp.toPx()
    val barWidth = ((spec.width - gap * (segments.size - 1)) / segments.size).coerceAtLeast(2f)
    segments.forEachIndexed { idx, segment ->
        val frac = ((segment.value - spec.range.min) / spec.range.span).toFloat().coerceIn(0f, 1f)
        val barHeight = (frac * spec.plot.height).coerceAtLeast(if (segment.value > 0.0) 2f else 0f)
        val color = spec.palette.getOrElse(idx) { Color.Transparent }.copy(alpha = alpha)
        val topLeft = Offset(spec.left + idx * (barWidth + gap), spec.plot.bottom - barHeight)
        drawRoundRect(color, topLeft, Size(barWidth, barHeight), radius)
    }
}

private fun DrawScope.drawStackedBars(spec: BarGroupDrawSpec, radius: CornerRadius, alpha: Float) {
    var cursorY = spec.plot.bottom
    spec.group.segments.forEachIndexed { idx, segment ->
        val frac = (maxOf(0.0, segment.value) / spec.range.span).toFloat().coerceIn(0f, 1f)
        val barHeight = (frac * spec.plot.height).coerceAtMost(cursorY - spec.plot.top)
        val color = spec.palette.getOrElse(idx) { Color.Transparent }.copy(alpha = alpha)
        cursorY -= barHeight
        drawRoundRect(color, Offset(spec.left, cursorY), Size(spec.width, barHeight), radius)
    }
}

@Composable
internal fun DonutRingCanvas(
    fractions: List<Float>,
    palette: List<Color>,
    hoveredIndex: Int?,
    trackColor: Color,
    onHover: (Int?) -> Unit,
) {
    Canvas(
        Modifier.fillMaxSize().chartPointerHover(
            key = fractions,
            onMove = { pos, bounds ->
                val center = minOf(bounds.width, bounds.height) * 0.5f
                val inner = (center - 20.dp.toPx()).coerceAtLeast(center * 0.45f)
                onHover(donutSegmentIndexAt(pos.x - center, pos.y - center, inner, center, fractions))
            },
            onExit = { onHover(null) },
        ),
    ) {
        val strokePx = 11.dp.toPx()
        val inset = strokePx * 0.65f
        val geometry = DonutRingGeometry(
            topLeft = Offset(inset, inset),
            arcSize = Size(size.width - inset * 2f, size.height - inset * 2f),
            strokePx = strokePx,
        )
        drawArc(trackColor, 0f, 360f, false, geometry.topLeft, geometry.arcSize, style = Stroke(strokePx))
        drawDonutArcs(fractions, palette, hoveredIndex, trackColor, geometry)
    }
}

private fun DrawScope.drawDonutArcs(
    fractions: List<Float>,
    palette: List<Color>,
    hoveredIndex: Int?,
    fallback: Color,
    geometry: DonutRingGeometry,
) {
    var startAngle = -90f
    fractions.forEachIndexed { idx, fraction ->
        if (fraction > 0f) {
            val sweep = (fraction * 360f - 2f).coerceAtLeast(1f)
            val active = hoveredIndex == null || hoveredIndex == idx
            val width = if (hoveredIndex == idx) geometry.strokePx * 1.18f else geometry.strokePx
            val color = palette.getOrElse(idx) { fallback }.copy(alpha = if (active) 1f else 0.45f)
            val stroke = Stroke(width, cap = StrokeCap.Butt)
            drawArc(color, startAngle, sweep, false, geometry.topLeft, geometry.arcSize, style = stroke)
            startAngle += fraction * 360f
        }
    }
}

@Composable
internal fun SignalChartTooltipCard(
    title: String,
    rows: List<SignalTooltipRow>,
    modifier: Modifier = Modifier,
) {
    val colors = MachineSignal.colors
    Column(
        modifier = modifier
            .clip(MachineSignal.shapes.tight)
            .background(colors.menu.copy(alpha = 0.96f))
            .border(MachineSignal.Stroke.hairline, colors.line, MachineSignal.shapes.tight)
            .padding(horizontal = MachineSignal.Space.s2, vertical = MachineSignal.Space.s1_5),
        verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_5),
    ) {
        if (title.isNotBlank()) SignalText(text = title, role = Type.Meta.strong, ink = Ink.Strong)
        rows.forEach { row ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(row.ink.color))
                SignalText(text = row.label, role = Type.Meta, ink = Ink.Muted)
                SignalText(text = row.value, role = Type.Data.strong.code, ink = Ink.Strong, tabular = true)
            }
        }
    }
}
