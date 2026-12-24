package dev.shibasis.reaktor.ui.machinesignal.surface

import dev.shibasis.reaktor.ui.machinesignal.shapes

import dev.shibasis.reaktor.surface.compose.lineBox
import dev.shibasis.reaktor.surface.Type
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.TextRole
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.compose.Badge
import dev.shibasis.reaktor.surface.compose.BadgeAppearance
import dev.shibasis.reaktor.surface.compose.BadgeSlots
import dev.shibasis.reaktor.surface.compose.BarsAppearance
import dev.shibasis.reaktor.surface.compose.ComposeFeedback
import dev.shibasis.reaktor.surface.compose.Range
import dev.shibasis.reaktor.surface.compose.RangeBarAppearance
import dev.shibasis.reaktor.surface.compose.SparklineAppearance
import dev.shibasis.reaktor.surface.compose.SparklineProperties
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.ProvenanceInk
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.StatusDot
import dev.shibasis.reaktor.ui.machinesignal.machineSignal
import dev.shibasis.reaktor.ui.machinesignal.signalOrBoard

/**
 * Tier 1 — Status Dot + Plain Text: calm status indicator without a pill box or border.
 * Use for routine Running / Healthy / Live / Synced readouts.
 */
@Composable
fun StatusDotText(
    label: String,
    ink: InkRole,
    modifier: Modifier = Modifier,
    textInk: InkRole = Ink.Text,
    role: TextRole = Type.Meta,
) = Row(
    modifier = modifier,
    horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
    verticalAlignment = Alignment.CenterVertically,
) {
    StatusDot(ink)
    Text(label, role = role, ink = textInk, lines = 1)
}

/** Tier 2 — Quiet Neutral Pill: `raised` fill + `1.dp lineSubtle` hairline border, `6.dp` radius. */
fun quietBadge(ink: InkRole = Ink.Muted, code: Boolean = false): BadgeAppearance =
    QuietBadge(ink, code).withMatrix(MatrixBadge(ink))

@Composable
fun QuietPill(label: String, modifier: Modifier = Modifier, ink: InkRole = Ink.Muted, code: Boolean = false) =
    Badge(modifier = modifier, appearance = quietBadge(ink, code)) { Text(label, lines = 1) }

/** Tier 3 — Semantic Alert Pill: hue @ 14% fill + hue @ 35% border + bold semantic ink. */
fun alertBadge(ink: InkRole = Ink.Warn, code: Boolean = false): BadgeAppearance =
    AlertBadge(ink, code).withMatrix(MatrixBadge(ink))

@Composable
fun AlertPill(label: String, modifier: Modifier = Modifier, ink: InkRole = Ink.Warn, code: Boolean = false) =
    Badge(modifier = modifier, appearance = alertBadge(ink, code)) { Text(label, lines = 1) }

private data class QuietBadge(val ink: InkRole, val code: Boolean) : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.signalOrBoard
        val color = signal.ink(ink)
        Box(
            Modifier
                .heightIn(min = MachineSignal.Badge.minHeight)
                .clip(BadgeShape)
                .background(signal.colors.raised)
                .border(MachineSignal.Stroke.hairline, signal.colors.lineSubtle, BadgeShape)
                .padding(horizontal = MachineSignal.Metrics.chipPaddingX, vertical = MachineSignal.Space.s0_5),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(color, if (code) signal.fonts.mono else signal.fonts.ui, MachineSignal.Type.meta, FontWeight.Medium)) { slots.content() }
        }
    }
}

private data class AlertBadge(val ink: InkRole, val code: Boolean) : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.signalOrBoard
        val color = signal.ink(ink)
        Box(
            Modifier
                .heightIn(min = MachineSignal.Badge.minHeight)
                .clip(BadgeShape)
                .background(color.copy(alpha = MachineSignal.Badge.alertAlpha))
                .border(MachineSignal.Stroke.hairline, color.copy(alpha = MachineSignal.Badge.alertBorderAlpha), BadgeShape)
                .padding(horizontal = MachineSignal.Metrics.chipPaddingX, vertical = MachineSignal.Space.s0_5),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(color, if (code) signal.fonts.mono else signal.fonts.ui, MachineSignal.Type.dataMicro, FontWeight.SemiBold)) { slots.content() }
        }
    }
}

fun toneBadge(tone: (MachineSignalColors) -> Color): BadgeAppearance = signalBadge(filled = false, tone)

fun filledBadge(tone: (MachineSignalColors) -> Color): BadgeAppearance = signalBadge(filled = true, tone)

fun toneBadge(ink: InkRole): BadgeAppearance = InkBadge(ink, filled = false).withMatrix(MatrixBadge(ink))

fun filledBadge(ink: InkRole): BadgeAppearance = InkBadge(ink, filled = true).withMatrix(MatrixBadge(ink, filled = true))

fun compactBadge(ink: InkRole): BadgeAppearance = CompactBadge(ink).withMatrix(MatrixBadge(ink))

private fun signalBadge(filled: Boolean, tone: (MachineSignalColors) -> Color): BadgeAppearance = object : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) =
        SignalBadge(theme.machineSignal, tone(theme.machineSignal.colors), filled, slots)
}

private data class InkBadge(val ink: InkRole, val filled: Boolean) : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) =
        SignalBadge(theme.machineSignal, theme.machineSignal.ink(ink), filled, slots)
}

@Composable
private fun SignalBadge(signal: MachineSignalSnapshot, color: Color, filled: Boolean, slots: BadgeSlots) {
    if (signal.mode == MachineSignalMode.Matrix) {
        MatrixBadgeFrame(signal, color, filled, slots)
        return
    }
    Box(
        Modifier
            .heightIn(min = MachineSignal.Badge.minHeight)
            .clip(if (signal.mode == MachineSignalMode.Matrix) signal.shapes.control else BadgeShape)
            .background(if (filled) color else color.copy(alpha = MachineSignal.Badge.alertAlpha))
            .then(if (filled) Modifier else Modifier.border(MachineSignal.Stroke.hairline, color.copy(alpha = MachineSignal.Badge.alertBorderAlpha), BadgeShape))
            .padding(horizontal = MachineSignal.Space.s1_5),
        contentAlignment = Alignment.Center,
    ) {
        ProvideLabel(Label(if (filled) signal.colors.onAccent else color, signal.fonts.ui, MachineSignal.Type.meta, if (filled) FontWeight.SemiBold else FontWeight.Medium)) { slots.content() }
    }
}

private data class CompactBadge(val ink: InkRole) : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.machineSignal
        val color = signal.ink(ink)
        Box(
            Modifier
                .heightIn(min = CompactBadgeHeight).lineBox(Type.Micro, MachineSignal.Space.none)
                .clip(BadgeShape)
                .background(color.copy(alpha = MachineSignal.Badge.alertAlpha))
                .border(MachineSignal.Stroke.hairline, color.copy(alpha = MachineSignal.Badge.alertBorderAlpha), BadgeShape)
                .padding(horizontal = MachineSignal.Space.s1_25),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(color, signal.fonts.ui, MachineSignal.Type.dataMicro, FontWeight.SemiBold)) { slots.content() }
        }
    }
}

fun provenanceBadge(truth: TruthClass): BadgeAppearance = object : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.signalOrBoard
        val colors = MachineSignal.provenance(truth)
        val ink = signal.ink(ProvenanceInk(truth))
        val background = if (signal.mode == MachineSignalMode.Dark) colors.soft else ink.copy(alpha = colors.soft.alpha)
        Box(
            Modifier
                .background(background, MachineSignal.shapes.control)
                .padding(horizontal = MachineSignal.Metrics.chipPaddingX, vertical = MachineSignal.Metrics.chipPaddingY),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(if (truth == TruthClass.Unknown) signal.colors.textFaint else ink, signal.fonts.ui, MachineSignal.Type.micro, FontWeight.SemiBold)) { slots.content() }
        }
    }
}.withMatrix(MatrixBadge(ProvenanceInk(truth)))

fun kindBadge(kind: String): BadgeAppearance = object : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) =
        KindFrame(theme.signalOrBoard, MachineSignal.entityColor(kind), slots)
}

fun kindBadge(ink: InkRole): BadgeAppearance = InkKindBadge(ink).withMatrix(MatrixBadge(ink))

private data class InkKindBadge(val ink: InkRole) : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) =
        theme.signalOrBoard.let { signal -> KindFrame(signal, signal.ink(ink), slots) }
}

@Composable
private fun KindFrame(signal: MachineSignalSnapshot, color: Color, slots: BadgeSlots) {
    if (signal.mode == MachineSignalMode.Matrix) {
        MatrixBadgeFrame(signal, color, false, slots)
        return
    }
    Box(
    Modifier
        .heightIn(min = MachineSignal.Metrics.kindBadgeHeight)
        .background(color.copy(alpha = 0.12f), MachineSignal.shapes.control)
        .padding(horizontal = MachineSignal.Metrics.kindBadgePaddingX),
    contentAlignment = Alignment.Center,
) {
    ProvideLabel(
        color,
        TextStyle(
            fontFamily = signal.fonts.mono,
            fontSize = MachineSignal.Type.dataMicro,
            fontWeight = FontWeight.Bold,
            letterSpacing = MachineSignal.Type.kindTracking,
        ),
    ) { slots.content() }
    }
}

fun pillBadge(ink: InkRole = Ink.Muted, code: Boolean = false): BadgeAppearance = PillBadge(ink, code, edged = false).withMatrix(MatrixBadge(ink))

fun chipBadge(ink: InkRole): BadgeAppearance = PillBadge(ink, code = true, edged = true).withMatrix(MatrixBadge(ink))

private data class PillBadge(val ink: InkRole, val code: Boolean, val edged: Boolean) : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.signalOrBoard
        val color = signal.ink(ink)
        Box(
            Modifier
                .background(if (edged) color.copy(alpha = .1f) else signal.colors.surfaceAlt.copy(alpha = .55f), MachineSignal.shapes.control)
                .padding(horizontal = MachineSignal.Metrics.chipPaddingX, vertical = MachineSignal.Metrics.chipPaddingY),
        ) {
            ProvideLabel(Label(color, if (code) signal.fonts.mono else signal.fonts.ui, MachineSignal.Type.micro, FontWeight.Medium)) { slots.content() }
        }
    }
}

val KeyBadge: BadgeAppearance = object : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.signalOrBoard
        Box(
            Modifier
                .heightIn(min = MachineSignal.Metrics.kbdHeight).lineBox(Type.Data.code, MachineSignal.Space.none)
                .background(signal.colors.raised, MachineSignal.shapes.tight)
                .border(MachineSignal.Stroke.hairline, signal.colors.line, MachineSignal.shapes.tight)
                .padding(horizontal = MachineSignal.Metrics.kbdPaddingX),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(signal.colors.textMuted, signal.fonts.mono, MachineSignal.Type.data, FontWeight.SemiBold)) { slots.content() }
        }
    }
}.withMatrix(MatrixBadge(Ink.Muted))

val NumberBadge: BadgeAppearance = object : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val signal = theme.signalOrBoard
        Box(
            Modifier
                .background(signal.colors.raisedAlt, MachineSignal.shapes.countBadge)
                .padding(horizontal = MachineSignal.Metrics.countBadgePaddingX, vertical = MachineSignal.Metrics.countBadgePaddingY),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(signal.colors.text, signal.fonts.mono, MachineSignal.Type.dataMicro, FontWeight.SemiBold)) { slots.content() }
        }
    }
}.withMatrix(MatrixBadge(Ink.Strong))

fun signalSparkline(tone: (MachineSignalColors) -> Color): SparklineAppearance = object : SparklineAppearance {
    @Composable
    override fun Content(properties: SparklineProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Unit) =
        SignalSparkline(properties, theme.machineSignal, tone(theme.machineSignal.colors))
}

fun signalSparkline(ink: InkRole): SparklineAppearance = InkSparkline(ink)

private data class InkSparkline(val ink: InkRole) : SparklineAppearance {
    @Composable
    override fun Content(properties: SparklineProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Unit) =
        SignalSparkline(properties, theme.machineSignal, theme.machineSignal.ink(ink))
}

@Composable
private fun SignalSparkline(properties: SparklineProperties, signal: MachineSignalSnapshot, color: Color) {
    val colors = signal.colors
    Canvas(Modifier.fillMaxSize()) {
        val step = size.width / (properties.values.size - 1)
        if (signal.mode == MachineSignalMode.Matrix) {
            for (row in 1..3) drawLine(colors.lineSubtle, Offset(0f, size.height * row / 4), Offset(size.width, size.height * row / 4), MachineSignal.Stroke.hairline.toPx())
        }
        properties.threshold?.let { line ->
            val y = size.height - line * size.height
            drawLine(colors.line, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
        }
        properties.values.zipWithNext().forEachIndexed { index, (from, to) ->
            if (signal.mode == MachineSignalMode.Matrix) {
                val corner = Offset((index + 1) * step, size.height - from * size.height)
                drawLine(color, Offset(index * step, corner.y), corner, MachineSignal.Stroke.hairline.toPx())
                drawLine(color, corner, Offset(corner.x, size.height - to * size.height), MachineSignal.Stroke.hairline.toPx())
            } else drawLine(color, Offset(index * step, size.height - from * size.height), Offset((index + 1) * step, size.height - to * size.height), strokeWidth = 1.5f)
        }
    }
}

fun signalBars(tone: (MachineSignalColors) -> Color): BarsAppearance = object : BarsAppearance {
    @Composable
    override fun Content(properties: List<Float>, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Unit) {
        val signal = theme.machineSignal
        val color = tone(signal.colors)
        Canvas(Modifier.fillMaxSize()) {
            val gap = 2.dp.toPx()
            val width = (size.width - gap * (properties.size - 1)) / properties.size.coerceAtLeast(1)
            properties.forEachIndexed { index, value ->
                val height = if (value == 0f) 1.dp.toPx() else size.height * value
                drawRect(
                    color = if (value == 0f) { if (signal.mode == MachineSignalMode.Matrix) signal.colors.lineSubtle else MachineSignal.Chart.empty } else if (signal.mode == MachineSignalMode.Matrix) color else color.copy(alpha = .35f + .5f * (index + 1) / properties.size),
                    topLeft = Offset(index * (width + gap), size.height - height),
                    size = Size(width, height),
                )
            }
            if (signal.mode == MachineSignalMode.Matrix) {
                val pitch = MachineSignal.Space.s1.toPx()
                var y = pitch
                while (y < size.height) {
                    drawLine(signal.colors.canvas, Offset(0f, y), Offset(size.width, y), MachineSignal.Stroke.hairline.toPx())
                    y += pitch
                }
            }
        }
    }
}

val HistogramBars: BarsAppearance = object : BarsAppearance {
    @Composable
    override fun Content(properties: List<Float>, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Unit) {
        val signal = theme.machineSignal
        Canvas(Modifier.fillMaxSize()) {
            repeat(4) { line ->
                val y = size.height * line / 3
                drawLine(signal.colors.textMuted.copy(alpha = .16f), Offset(0f, y), Offset(size.width, y))
            }
            val width = size.width / properties.size.coerceAtLeast(1)
            properties.forEachIndexed { index, value ->
                if (value > 0f) drawRect(signal.colors.source, Offset(index * width + width * .12f, size.height * (1 - value)), Size(width * .76f, size.height * value))
            }
        }
    }
}

fun signalRangeBar(tone: (MachineSignalColors) -> Color): RangeBarAppearance = object : RangeBarAppearance {
    @Composable
    override fun Content(properties: Range, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Unit) =
        SignalRangeBar(properties, tone(theme.machineSignal.colors), theme.machineSignal)
}

fun signalRangeBar(ink: InkRole): RangeBarAppearance = InkRangeBar(ink)

private data class InkRangeBar(val ink: InkRole) : RangeBarAppearance {
    @Composable
    override fun Content(properties: Range, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Unit) =
        SignalRangeBar(properties, theme.machineSignal.ink(ink), theme.machineSignal)
}

@Composable
private fun SignalRangeBar(properties: Range, color: Color, signal: MachineSignalSnapshot) {
    if (signal.mode == MachineSignalMode.Matrix) {
        MatrixSegments(signal, properties.start, properties.end, color, Modifier.fillMaxWidth().height(MachineSignal.Space.s3))
        return
    }
    Box(Modifier.fillMaxWidth().height(10.dp)) {
        Box(Modifier.fillMaxWidth(properties.end).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
            Box(
                Modifier
                    .fillMaxWidth(if (properties.end <= 0f) 1f else ((properties.end - properties.start) / properties.end).coerceIn(0.02f, 1f))
                    .height(8.dp)
                    .clip(RangeShape)
                    .background(color),
            )
        }
    }
}

private val BadgeShape = RoundedCornerShape(MachineSignal.Badge.radius)
private val CompactBadgeHeight = MachineSignal.Badge.compactHeight
private val RangeShape = RoundedCornerShape(2.dp)
