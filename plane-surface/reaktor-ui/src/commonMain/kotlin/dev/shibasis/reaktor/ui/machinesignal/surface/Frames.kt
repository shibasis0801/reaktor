package dev.shibasis.reaktor.ui.machinesignal.surface

import dev.shibasis.reaktor.ui.machinesignal.shapes

import dev.shibasis.reaktor.surface.compose.lineBox
import dev.shibasis.reaktor.surface.Type
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.IntrinsicSize
import dev.shibasis.reaktor.surface.compose.Align
import dev.shibasis.reaktor.surface.compose.Placement
import dev.shibasis.reaktor.surface.compose.RowAppearance
import dev.shibasis.reaktor.surface.compose.RowProperties
import dev.shibasis.reaktor.surface.compose.RowSlots
import dev.shibasis.reaktor.surface.compose.RowState
import dev.shibasis.reaktor.surface.compose.Side
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.PressProperties
import dev.shibasis.reaktor.surface.PressState
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.TooltipState
import dev.shibasis.reaktor.surface.compose.BarAppearance
import dev.shibasis.reaktor.surface.compose.BarSlots
import dev.shibasis.reaktor.surface.compose.ButtonAppearance
import dev.shibasis.reaktor.surface.compose.ButtonSlots
import dev.shibasis.reaktor.surface.compose.ComposeFeedback
import dev.shibasis.reaktor.surface.compose.FindingAppearance
import dev.shibasis.reaktor.surface.compose.FindingProperties
import dev.shibasis.reaktor.surface.compose.FindingSlots
import dev.shibasis.reaktor.surface.compose.IconAppearance
import dev.shibasis.reaktor.surface.compose.ItemAppearance
import dev.shibasis.reaktor.surface.compose.ItemProperties
import dev.shibasis.reaktor.surface.compose.ItemSlots
import dev.shibasis.reaktor.surface.compose.MetricAppearance
import dev.shibasis.reaktor.surface.compose.MetricSlots
import dev.shibasis.reaktor.surface.compose.PropertyAppearance
import dev.shibasis.reaktor.surface.compose.PropertySlots
import dev.shibasis.reaktor.surface.compose.SectionAppearance
import dev.shibasis.reaktor.surface.compose.SectionSlots
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import dev.shibasis.reaktor.surface.compose.TipContent
import dev.shibasis.reaktor.surface.compose.TooltipAppearance
import dev.shibasis.reaktor.surface.compose.TooltipSlots
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.StatusDot
import dev.shibasis.reaktor.ui.machinesignal.machineSignal
import dev.shibasis.reaktor.ui.machinesignal.signalOrBoard

private val ToolStripHeight = 32.dp
private val ToolButtonSize = 24.dp
private val PinTipWidth = 380.dp
private val SectionHeading = MachineSignal.Editor.label
private val PropertyLabelWidth = 132.dp
private val DetailLabelWidth = 120.dp
private val TileWidth = 150.dp
private val TileTrendHeight = 18.dp
private val KpiValue = 18.sp
private val AuthFindingMarkWidth = 78.dp
private val AuthFindingFixWidth = 220.dp
private val CloudFindingTitle = 12.5.sp
private val VerdictLarge = 20.sp
private val DropdownMargin = 48.dp
private val PanelHeaderHeight = 34.dp

val SignalIcon: IconAppearance = object : IconAppearance {
    @Composable
    override fun tint(ink: InkRole?, theme: ThemeSnapshot): Color = ink?.let(theme.machineSignal::ink) ?: LocalContentColor.current

    @Composable
    override fun Content(painter: androidx.compose.ui.graphics.painter.Painter, modifier: Modifier, ink: InkRole?, theme: ThemeSnapshot) {
        if ((theme as? MachineSignalSnapshot)?.mode == MachineSignalMode.Matrix) MatrixIcon(painter, modifier, tint(ink, theme))
        else super.Content(painter, modifier, ink, theme)
    }
}

val ToolStrip: BarAppearance = strip(ToolStripHeight, MachineSignal.Editor.controlGap).withMatrix(MatrixBar(ToolStripHeight, MachineSignal.Editor.controlGap))

val StatusStrip: BarAppearance = strip(MachineSignal.Editor.statusHeight, MachineSignal.Space.s3).withMatrix(MatrixBar(MachineSignal.Editor.statusHeight, MachineSignal.Space.s3))

private fun strip(height: Dp, gap: Dp): BarAppearance = object : BarAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BarSlots) = Row(
        Modifier.fillMaxWidth().heightIn(min = height).lineBox(Type.Meta, MachineSignal.Space.s1 / 2).padding(horizontal = MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap),
        content = slots.content,
    )
}

val SegmentTrack: BarAppearance = object : BarAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BarSlots) {
        val colors = theme.machineSignal.colors
        Row(
            Modifier.heightIn(min = MachineSignal.Editor.controlHeight).lineBox(Type.Label, MachineSignal.Space.s1 / 2).height(IntrinsicSize.Min).clip(MachineSignal.shapes.panel).background(colors.canvas.copy(alpha = .65f)).padding(MachineSignal.Space.s0_75),
            verticalAlignment = Alignment.CenterVertically,
            content = slots.content,
        )
    }
}.withMatrix(MatrixSegmentTrack)

val SegmentItem: ItemAppearance = object : ItemAppearance {
    @Composable
    override fun Content(properties: ItemProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ItemSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        Box(
            Modifier.fillMaxHeight().clip(MachineSignal.shapes.control).background(when { properties.selected -> colors.raised; state.hovered -> colors.surfaceAlt; else -> Color.Transparent })
                .then(if (state.focusVisible) Modifier.border(signal.metrics.focusRing, colors.accent.copy(alpha = feedback.focus)) else Modifier)
                .padding(horizontal = MachineSignal.Space.s2),
            contentAlignment = Alignment.Center,
        ) {
            ProvideLabel(Label(if (properties.selected) colors.textStrong else colors.textMuted, signal.fonts.ui, MachineSignal.Editor.label, if (properties.selected) FontWeight.Medium else FontWeight.Normal)) { slots.content() }
        }
    }
}.withMatrix(MatrixTab)

val CardItem: ItemAppearance = object : ItemAppearance {
    @Composable
    override fun Content(properties: ItemProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ItemSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        val edge = when {
            state.focusVisible -> colors.accent.copy(alpha = feedback.focus)
            properties.selected -> colors.accent
            else -> colors.line
        }
        Box(
            Modifier.fillMaxWidth().clip(MachineSignal.shapes.panel).background(when { properties.selected -> colors.raised; state.hovered -> colors.surfaceAlt; else -> colors.surface })
                .border(if (properties.selected || state.focusVisible) signal.metrics.focusRing else MachineSignal.Stroke.hairline, edge, MachineSignal.shapes.panel)
                .padding(MachineSignal.Space.s3),
        ) {
            ProvideLabel(Label(colors.textStrong, signal.fonts.ui, MachineSignal.Editor.label, FontWeight.Normal)) { slots.content() }
        }
    }
}.withMatrix(MatrixTab)

fun cardButton(selected: Boolean = false): ButtonAppearance = if (selected) SelectedCardButton else IdleCardButton

private val IdleCardButton: ButtonAppearance = CardButton(false)
private val SelectedCardButton: ButtonAppearance = CardButton(true)

private data class CardButton(val selected: Boolean) : ButtonAppearance {
    @Composable
    override fun Content(properties: PressProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ButtonSlots) {
        CardItem.Content(ItemProperties(selected, properties.enabled), state, theme, feedback, ItemSlots(null, slots.content))
    }
}

fun filterChip(ink: InkRole): ItemAppearance = AccentChip(ink)

private data class AccentChip(val ink: InkRole) : ItemAppearance {
    @Composable
    override fun Content(properties: ItemProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ItemSlots) {
        val signal = theme.machineSignal
        FilterChip.Content(properties, state, signal.copy(colors = signal.colors.copy(controlAccent = signal.ink(ink))), feedback, slots)
    }
}

fun tintChip(ink: InkRole): ItemAppearance = TintChip(ink).withMatrix(AccentChip(ink))

private data class TintChip(val ink: InkRole) : ItemAppearance {
    @Composable
    override fun Content(properties: ItemProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ItemSlots) {
        val signal = theme.machineSignal
        val shape = RoundedCornerShape(MachineSignal.Editor.controlRadius)
        Box(
            Modifier.clip(shape).background(signal.ink(ink).copy(alpha = if (properties.selected) .3f else .12f))
                .then(if (state.focusVisible) Modifier.border(signal.metrics.focusRing, signal.colors.accent.copy(alpha = feedback.focus), shape) else Modifier)
                .padding(horizontal = MachineSignal.Space.s1_5, vertical = MachineSignal.Space.s0_5),
            propagateMinConstraints = true,
        ) { slots.content() }
    }
}

fun toolButton(active: Boolean): ButtonAppearance = if (active) ActiveToolButton else IdleToolButton

private val IdleToolButton: ButtonAppearance = ToolButtonLook(active = false).withMatrix(MatrixButton(dev.shibasis.reaktor.ui.machinesignal.SignalTone.Ghost))

private val ActiveToolButton: ButtonAppearance = ToolButtonLook(active = true).withMatrix(MatrixButton(dev.shibasis.reaktor.ui.machinesignal.SignalTone.Ghost, active = true))

private data class ToolButtonLook(val active: Boolean) : ButtonAppearance {
    @Composable
    override fun Content(properties: PressProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ButtonSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        Box(
            Modifier.size(ToolButtonSize).clip(RoundedCornerShape(MachineSignal.Editor.controlRadius))
                .background(
                    when {
                        active -> colors.controlAccentSoft
                        state.hovered && properties.enabled -> colors.raised
                        else -> Color.Transparent
                    },
                )
                .then(if (state.focusVisible) Modifier.border(signal.metrics.focusRing, colors.accent.copy(alpha = feedback.focus), MachineSignal.shapes.control) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            val tint = when {
                !properties.enabled -> colors.line
                active -> colors.controlAccent
                else -> colors.textMuted
            }
            CompositionLocalProvider(LocalContentColor provides tint, content = slots.content)
        }
    }
}

val NavigationRow: RowAppearance = object : RowAppearance {
    @Composable
    override fun Content(properties: RowProperties, state: RowState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: RowSlots) =
        NavigationFrame(theme.machineSignal, properties.selected, state.hovered, state.focusVisible, feedback, slots.content)
}.withMatrix(MatrixNavigationRow)

fun navigationButton(selected: Boolean): ButtonAppearance = if (selected) SelectedNavigationButton else IdleNavigationButton

private val IdleNavigationButton: ButtonAppearance = NavigationButton(selected = false).withMatrix(MatrixNavigationButton(selected = false))

private val SelectedNavigationButton: ButtonAppearance = NavigationButton(selected = true).withMatrix(MatrixNavigationButton(selected = true))

private data class NavigationButton(val selected: Boolean) : ButtonAppearance {
    @Composable
    override fun Content(properties: PressProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: ButtonSlots) =
        NavigationFrame(theme.machineSignal, selected, state.hovered, state.focusVisible, feedback, slots.content)
}

@Composable
private fun NavigationFrame(signal: MachineSignalSnapshot, selected: Boolean, hovered: Boolean, focused: Boolean, feedback: ComposeFeedback, content: @Composable () -> Unit) {
    val colors = signal.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = MachineSignal.Space.s2, vertical = MachineSignal.Space.s0_5)
            .heightIn(min = MachineSignal.Editor.layerRowHeight).clip(MachineSignal.shapes.control)
            .background(when { selected -> colors.raised; hovered -> colors.surfaceAlt.copy(alpha = .5f); else -> Color.Transparent })
            .then(if (focused) Modifier.border(signal.metrics.focusRing, colors.accent.copy(alpha = feedback.focus), MachineSignal.shapes.control) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2)) {
            ProvideLabel(signal.label(if (selected) colors.textStrong else colors.textMuted, MachineSignal.Type.body, if (selected) FontWeight.Medium else FontWeight.Normal), content)
        }
    }
}

fun tabStrip(scroll: ScrollState): BarAppearance = TabStrip(scroll)

private data class TabStrip(val scroll: ScrollState) : BarAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BarSlots) {
        val colors = theme.machineSignal.colors
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = MachineSignal.Metrics.shellPaddingX),
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Metrics.subTabGap),
                verticalAlignment = Alignment.CenterVertically,
                content = slots.content,
            )
            Box(Modifier.fillMaxWidth().height(MachineSignal.Stroke.hairline).background(colors.lineSubtle))
        }
    }
}

val DropdownPlacement = Placement(Side.Below, Align.Start, gap = MachineSignal.Space.none, margin = DropdownMargin)

fun pinTip(ink: InkRole): TooltipAppearance = PinTip(ink).withMatrix(MatrixTooltip)

private data class PinTip(val ink: InkRole) : TooltipAppearance {
    @Composable
    override fun Content(properties: TipContent, state: TooltipState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: TooltipSlots) {
        val signal = theme.machineSignal
        val shape = MachineSignal.shapes.panel
        Column(
            Modifier.widthIn(max = PinTipWidth).clip(shape).background(signal.colors.raised)
                .border(MachineSignal.Stroke.hairline, signal.ink(ink).copy(alpha = .5f), shape).padding(MachineSignal.Space.s2_5),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_75),
        ) { slots.tip() }
    }
}

val InspectorSection: SectionAppearance = object : SectionAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: SectionSlots) {
        val signal = theme.machineSignal
        Column(Modifier.fillMaxWidth().padding(top = MachineSignal.Space.s3)) {
            Box(Modifier.fillMaxWidth().height(MachineSignal.Stroke.hairline).background(signal.colors.lineSubtle))
            Row(Modifier.fillMaxWidth().padding(horizontal = MachineSignal.Space.s4, vertical = MachineSignal.Space.s2), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { ProvideLabel(signal.label(signal.colors.textMuted, SectionHeading, FontWeight.SemiBold), slots.heading) }
                slots.trailing?.let { ProvideLabel(signal.label(signal.colors.textMuted, SectionHeading), it) }
            }
            slots.content(this)
        }
    }
}.withMatrix(MatrixSection(MachineSignal.Space.none, framed = false))

/** Standard reading/container max-width categories across ultrawide and standard monitors. */
enum class ContentMeasure(val maxWidth: Dp) {
    Prose(MachineSignal.Measure.prose),
    Form(MachineSignal.Measure.form),
    Ledger(MachineSignal.Measure.ledger),
}

/**
 * Vertically scrollable container that keeps prose, forms, and card grids within a comfortable
 * reading measure and centers them horizontally when the viewport exceeds [measure].
 */
@Composable
fun MeasuredScrollContainer(
    measure: ContentMeasure = ContentMeasure.Form,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    contentPadding: PaddingValues = PaddingValues(horizontal = MachineSignal.Space.s5, vertical = MachineSignal.Space.s4),
    contentSpacing: Dp = MachineSignal.Space.s4,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier = modifier.fillMaxSize().verticalScroll(scrollState),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = measure.maxWidth)
                .fillMaxWidth()
                .padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(contentSpacing),
            content = content,
        )
    }
}

val InlineSection: SectionAppearance = object : SectionAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: SectionSlots) {
        val signal = theme.machineSignal
        Column(Modifier.fillMaxWidth().padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s1_5)) {
            ProvideLabel(signal.label(signal.colors.textMuted, SectionHeading, FontWeight.SemiBold), slots.heading)
            Spacer(Modifier.height(MachineSignal.Space.s1))
            slots.content(this)
        }
    }
}.withMatrix(MatrixSection(MachineSignal.Space.none, framed = false))

val StackSection: SectionAppearance = object : SectionAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: SectionSlots) {
        val signal = theme.machineSignal
        Column(verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1)) {
            ProvideLabel(signal.label(signal.colors.textMuted, SectionHeading, FontWeight.SemiBold), slots.heading)
            slots.content(this)
        }
    }
}.withMatrix(MatrixSection(MachineSignal.Space.none, framed = false))

val CardSection: SectionAppearance = CardSectionLook(false).withMatrix(MatrixSection())

fun cardSection(selected: Boolean = false, heading: Boolean = true): SectionAppearance = when {
    heading -> if (selected) SelectedCardSection else CardSection
    selected -> SelectedCardBody
    else -> CardBody
}

private val SelectedCardSection: SectionAppearance = CardSectionLook(true).withMatrix(MatrixSection())

private val CardBody: SectionAppearance = CardSectionLook(false, heading = false).withMatrix(MatrixSection(heading = false))
private val SelectedCardBody: SectionAppearance = CardSectionLook(true, heading = false).withMatrix(MatrixSection(heading = false))

private data class CardSectionLook(val selected: Boolean, val heading: Boolean = true) : SectionAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: SectionSlots) {
        val signal = theme.machineSignal
        CardItem.Content(ItemProperties(selected, true), PressState(false, false, false), theme, feedback, ItemSlots(null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
                if (heading) ProvideLabel(signal.label(signal.colors.textFaint, MachineSignal.Editor.meta)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
                        Box(Modifier.weight(1f)) { slots.heading() }
                        slots.trailing?.invoke()
                    }
                }
                slots.content(this)
            }
        })
    }
}

val PanelSection: SectionAppearance = SignalPanelSection(MachineSignal.Space.s3).withMatrix(MatrixSection())

val FlushPanelSection: SectionAppearance = SignalPanelSection(MachineSignal.Space.none).withMatrix(MatrixSection(MachineSignal.Space.none))

private data class SignalPanelSection(val inset: Dp) : SectionAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: SectionSlots) {
        val signal = theme.signalOrBoard
        Column(Modifier.clip(MachineSignal.shapes.panel).background(signal.colors.surface)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = PanelHeaderHeight).lineBox(Type.Body, MachineSignal.Space.s1 / 2).padding(horizontal = MachineSignal.Space.s4, vertical = MachineSignal.Space.s2),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProvideLabel(signal.label(signal.colors.text, MachineSignal.Type.body, FontWeight.Medium), slots.heading)
                slots.trailing?.let { trailing ->
                    Row(horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2), verticalAlignment = Alignment.CenterVertically) { trailing() }
                }
            }
            Column(Modifier.padding(inset)) { slots.content(this) }
        }
    }
}

val InspectorProperty: PropertyAppearance = labelled(PropertyLabelWidth, MachineSignal.Space.none, Modifier.padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s1_5)).withMatrix(MatrixProperty(PropertyLabelWidth))

val DetailProperty: PropertyAppearance = labelled(DetailLabelWidth, MachineSignal.Space.s2, Modifier).withMatrix(MatrixProperty(DetailLabelWidth))

private fun labelled(width: Dp, gap: Dp, inset: Modifier): PropertyAppearance = object : PropertyAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: PropertySlots) {
        val signal = theme.machineSignal
        Row(Modifier.fillMaxWidth().then(inset), horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.Top) {
            Box(Modifier.width(width)) { ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.label), slots.label) }
            ProvideLabel(signal.label(signal.colors.textStrong, MachineSignal.Editor.label)) { slots.value(this) }
        }
    }
}

fun glanceProperty(labelWidth: Dp): PropertyAppearance = GlanceProperty(labelWidth).withMatrix(MatrixProperty(labelWidth))

private data class GlanceProperty(val labelWidth: Dp) : PropertyAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: PropertySlots) {
        val signal = theme.machineSignal
        Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.width(labelWidth).padding(top = MachineSignal.Space.s0_25)) {
                ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.meta), slots.label)
            }
            slots.value(this)
        }
    }
}

val StatusProperty: PropertyAppearance = object : PropertyAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: PropertySlots) {
        val signal = theme.machineSignal
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.meta), slots.label)
            ProvideLabel(signal.label(signal.colors.text, MachineSignal.Editor.meta)) { slots.value(this) }
        }
    }
}.withMatrix(MatrixProperty(MachineSignal.Editor.navigatorWidth / 3))

val TileMetric: MetricAppearance = object : MetricAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: MetricSlots) {
        val signal = theme.machineSignal
        Column(
            Modifier.width(TileWidth).padding(horizontal = MachineSignal.Space.s4, vertical = MachineSignal.Space.s3),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_5),
        ) {
            ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.meta), slots.label)
            ProvideLabel(signal.label(signal.colors.textStrong, MachineSignal.Type.display, FontWeight.SemiBold), slots.value)
            slots.trend?.let { Box(Modifier.fillMaxWidth().height(TileTrendHeight), propagateMinConstraints = true) { it() } }
            slots.detail?.let { ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.meta), it) }
        }
    }
}.withMatrix(MatrixMetric)

val StatMetric: MetricAppearance = object : MetricAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: MetricSlots) {
        val signal = theme.machineSignal
        Column(
            Modifier.clip(MachineSignal.shapes.panel).background(signal.colors.surface).padding(horizontal = MachineSignal.Space.s2_5, vertical = MachineSignal.Space.s1_75),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_25),
        ) {
            ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.label), slots.label)
            ProvideLabel(signal.label(signal.colors.textStrong, MachineSignal.Type.display, FontWeight.SemiBold), slots.value)
            slots.detail?.let { ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Type.fine), it) }
        }
    }
}.withMatrix(MatrixMetric)

val KpiMetric: MetricAppearance = object : MetricAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: MetricSlots) {
        val signal = theme.machineSignal
        val shape = MachineSignal.shapes.panel
        Column(
            Modifier.clip(shape).background(signal.colors.raised.copy(alpha = .45f))
                .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2),
        ) {
            ProvideLabel(signal.label(signal.colors.textMuted, MachineSignal.Editor.meta), slots.label)
            ProvideLabel(signal.label(signal.colors.text, KpiValue, FontWeight.SemiBold, mono = true), slots.value)
        }
    }
}.withMatrix(MatrixMetric)

fun authFinding(ink: InkRole): FindingAppearance = AuthFinding(ink).withMatrix(MatrixFinding(ink))

private data class AuthFinding(val ink: InkRole) : FindingAppearance {
    @Composable
    override fun Content(properties: FindingProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FindingSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        val tone = signal.ink(ink)
        val shape = MachineSignal.shapes.panel
        Row(
            Modifier.fillMaxWidth().clip(shape).background(if (properties.selected) tone.copy(alpha = .12f) else colors.surface)
                .border(MachineSignal.Stroke.hairline, if (properties.selected) tone.copy(alpha = .4f) else Color.Transparent, shape).padding(MachineSignal.Space.s2_5),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2_5),
        ) {
            Column(Modifier.width(AuthFindingMarkWidth), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_25)) {
                    ProvideLabel(signal.label(tone, MachineSignal.Type.fine, FontWeight.SemiBold), slots.mark)
                }
                slots.aside?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Type.fine), it) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_75)) {
                ProvideLabel(signal.label(colors.text, MachineSignal.Editor.label, FontWeight.Medium), slots.title)
                slots.detail?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Editor.meta), it) }
                slots.evidence?.let { ProvideLabel(signal.label(colors.text.copy(alpha = .85f), MachineSignal.Type.data, mono = true), it) }
            }
            slots.fix?.let { fix ->
                Column(Modifier.width(AuthFindingFixWidth), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_75)) {
                    ProvideLabel(signal.label(colors.text, MachineSignal.Editor.meta), fix)
                }
            }
        }
    }
}

fun graphFinding(ink: InkRole): FindingAppearance = GraphFinding(ink).withMatrix(MatrixFinding(ink))

private data class GraphFinding(val ink: InkRole) : FindingAppearance {
    @Composable
    override fun Content(properties: FindingProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FindingSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        val tone = signal.ink(ink)
        Column(
            Modifier.fillMaxWidth().padding(vertical = MachineSignal.Space.s1_25).background(tone.copy(alpha = .06f), MachineSignal.shapes.panel)
                .padding(MachineSignal.Space.s2_5),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5), verticalAlignment = Alignment.CenterVertically) {
                slots.mark()
                slots.aside?.invoke()
                ProvideLabel(signal.label(colors.text, MachineSignal.Editor.label, FontWeight.SemiBold), slots.title)
            }
            slots.detail?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Editor.meta), it) }
            slots.fix?.let { ProvideLabel(signal.label(colors.text, MachineSignal.Editor.meta), it) }
            slots.evidence?.invoke()
        }
    }
}

fun cloudFinding(ink: InkRole): FindingAppearance = CloudFinding(ink).withMatrix(MatrixFinding(ink))

private data class CloudFinding(val ink: InkRole) : FindingAppearance {
    @Composable
    override fun Content(properties: FindingProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FindingSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        val tone = signal.ink(ink)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = MachineSignal.Space.s2, vertical = MachineSignal.Space.s0_75).clip(MachineSignal.shapes.panel)
                .background(tone.copy(alpha = .06f)).padding(MachineSignal.Space.s2),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_75),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5)) {
                slots.mark()
                slots.aside?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Type.fine), it) }
            }
            ProvideLabel(signal.label(colors.text, CloudFindingTitle, FontWeight.Medium), slots.title)
            slots.detail?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Editor.meta), it) }
            slots.fix?.let { ProvideLabel(signal.label(colors.text.copy(alpha = .85f), MachineSignal.Editor.meta), it) }
            slots.evidence?.invoke()
        }
    }
}

fun glanceFinding(ink: InkRole): FindingAppearance = GlanceFinding(ink).withMatrix(MatrixFinding(ink))

private data class GlanceFinding(val ink: InkRole) : FindingAppearance {
    @Composable
    override fun Content(properties: FindingProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FindingSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(MachineSignal.Editor.controlRadius))
                .background(if (properties.selected) signal.ink(ink).copy(alpha = .14f) else colors.canvas.copy(alpha = .5f))
                .padding(horizontal = MachineSignal.Space.s1_75, vertical = MachineSignal.Space.s1_25),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_75),
        ) {
            Box(Modifier.padding(top = MachineSignal.Space.s1)) { slots.mark() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_25)) {
                ProvideLabel(signal.label(colors.text, MachineSignal.Editor.meta), slots.title)
                slots.aside?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Type.fine), it) }
            }
        }
    }
}

fun analyticsFinding(ink: InkRole): FindingAppearance = AnalyticsFinding(ink).withMatrix(MatrixFinding(ink))

private data class AnalyticsFinding(val ink: InkRole) : FindingAppearance {
    @Composable
    override fun Content(properties: FindingProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FindingSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        val tone = signal.ink(ink)
        Row(
            Modifier.fillMaxWidth().clip(MachineSignal.shapes.panel).background(tone.copy(alpha = .08f))
                .padding(horizontal = MachineSignal.Space.s2_5, vertical = MachineSignal.Space.s1_5),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        ) {
            ProvideLabel(signal.label(tone, MachineSignal.Editor.meta, FontWeight.SemiBold), slots.mark)
            Column(Modifier.weight(1f)) {
                ProvideLabel(signal.label(colors.text, MachineSignal.Editor.meta, FontWeight.SemiBold), slots.title)
                slots.detail?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Editor.meta), it) }
            }
        }
    }
}

fun verdictFinding(ink: InkRole): FindingAppearance = VerdictFinding(ink, MachineSignal.Space.s3_5, VerdictLarge).withMatrix(MatrixFinding(ink))

fun bannerFinding(ink: InkRole): FindingAppearance = VerdictFinding(ink, MachineSignal.Space.s3, MachineSignal.Type.title3).withMatrix(MatrixFinding(ink))

private data class VerdictFinding(val ink: InkRole, val inset: Dp, val verdict: TextUnit) : FindingAppearance {
    @Composable
    override fun Content(properties: FindingProperties, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FindingSlots) {
        val signal = theme.machineSignal
        val colors = signal.colors
        val tone = signal.ink(ink)
        val shape = MachineSignal.shapes.panel
        Row(
            Modifier.fillMaxWidth().clip(shape).background(tone.copy(alpha = .12f)).border(MachineSignal.Stroke.hairline, tone.copy(alpha = .5f), shape).padding(inset),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
        ) {
            ProvideLabel(signal.label(tone, verdict, FontWeight.Bold), slots.mark)
            Column(Modifier.weight(1f)) {
                slots.aside?.let { ProvideLabel(signal.label(colors.textMuted, MachineSignal.Editor.meta), it) }
                ProvideLabel(signal.label(colors.text, MachineSignal.Editor.label), slots.title)
            }
        }
    }
}

private fun MachineSignalSnapshot.label(color: Color, size: TextUnit, weight: FontWeight = FontWeight.Normal, mono: Boolean = false) =
    Label(color, if (mono) fonts.mono else fonts.ui, size, weight)
