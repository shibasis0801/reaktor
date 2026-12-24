package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.FillRole
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.Line
import dev.shibasis.reaktor.surface.LineRole
import dev.shibasis.reaktor.surface.PressProperties
import dev.shibasis.reaktor.surface.PressState
import dev.shibasis.reaktor.surface.Rgba
import dev.shibasis.reaktor.surface.TextRole
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.TypeFace
import dev.shibasis.reaktor.surface.TypeScale
import dev.shibasis.reaktor.surface.TypeWeight
import dev.shibasis.reaktor.surface.ViewState

val Rgba.color: Color get() = Color(argb)

fun Color.toRgba(): Rgba = Rgba(toArgb().toLong() and 0xFFFFFFFFL)

fun TypeWeight.toFontWeight(): FontWeight = when (this) {
    TypeWeight.Regular -> FontWeight.Normal
    TypeWeight.Medium -> FontWeight.Medium
    TypeWeight.Strong -> FontWeight.SemiBold
    TypeWeight.Bold -> FontWeight.Bold
}

fun <P : Any, S : Any, Slots : Any> themed(
    key: AppearanceKey<ComposeAppearance<P, S, Slots>>,
): ComposeAppearance<P, S, Slots> = object : ComposeAppearance<P, S, Slots> {
    @Composable
    override fun Content(properties: P, state: S, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: Slots) {
        LocalAppearances.current[key].Content(properties, state, theme, feedback, slots)
    }
}

fun themedField(key: AppearanceKey<FieldAppearance>): FieldAppearance = object : FieldAppearance {
    @Composable
    override fun textStyle(properties: FieldProperties, theme: ThemeSnapshot): TextStyle =
        LocalAppearances.current[key].textStyle(properties, theme)

    @Composable
    override fun cursor(properties: FieldProperties, theme: ThemeSnapshot): Brush =
        LocalAppearances.current[key].cursor(properties, theme)

    @Composable
    override fun Content(properties: FieldProperties, state: PressState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: FieldSlots) {
        LocalAppearances.current[key].Content(properties, state, theme, feedback, slots)
    }
}

private fun Modifier.focusRing(visible: Boolean, color: Color, width: Dp, radius: Dp): Modifier =
    if (!visible) {
        this
    } else {
        drawWithContent {
            drawContent()
            val stroke = width.toPx()
            val inset = stroke / 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                cornerRadius = CornerRadius(radius.toPx(), radius.toPx()),
                style = Stroke(width = stroke),
            )
        }
    }

private fun schemaButtonAppearance(
    fillRole: FillRole?,
    hoverFillRole: FillRole?,
    lineRole: LineRole?,
    square: Boolean = false,
): ButtonAppearance = object : ButtonAppearance {
    @Composable
    override fun Content(
        properties: PressProperties,
        state: PressState,
        theme: ThemeSnapshot,
        feedback: ComposeFeedback,
        slots: ButtonSlots,
    ) {
        val schema = theme.schema
        val radius = schema.shapes.control.dp
        val shape = RoundedCornerShape(radius)
        val baseFill = fillRole?.let { schema.fill(it).color } ?: Color.Transparent
        val hoverFill = hoverFillRole?.let { schema.fill(it).color } ?: baseFill
        val fill = when {
            state.pressed -> hoverFill.copy(alpha = (hoverFill.alpha.coerceAtLeast(0.18f) * 0.86f).coerceIn(0f, 1f))
            state.hovered -> hoverFill
            else -> baseFill
        }
        val borderColor = lineRole?.let { schema.line(it).color }
        val minHeight = schema.density.control.dp
        val minWidth = if (square) schema.density.hit.dp else minHeight
        val padX = if (square) 0.dp else schema.density.padX.dp
        Row(
            Modifier
                .alpha(if (properties.enabled) 1f else 0.45f)
                .defaultMinSize(minWidth = minWidth, minHeight = minHeight)
                .clip(shape)
                .background(fill)
                .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier)
                .focusRing(state.focusVisible, schema.line(Line.Focus).color, schema.density.focusRing.dp, radius)
                .padding(horizontal = padX),
            horizontalArrangement = Arrangement.spacedBy(schema.density.gap.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slots.content()
        }
    }
}

val SchemaButton: ButtonAppearance = schemaButtonAppearance(Fill.Raised, Fill.Hover, Line.Regular)
val SchemaPrimaryButton: ButtonAppearance = schemaButtonAppearance(Fill.Accent, Fill.Accent, null)
val SchemaQuietButton: ButtonAppearance = schemaButtonAppearance(null, Fill.Hover, null)
val SchemaDangerButton: ButtonAppearance = schemaButtonAppearance(Fill.DangerSoft, Fill.DangerSoft, Line.Danger)
val SchemaIconButton: ButtonAppearance = schemaButtonAppearance(Fill.Raised, Fill.Hover, Line.Subtle, square = true)

private fun schemaFieldAppearance(
    fillRole: FillRole?,
    bordered: Boolean,
    pill: Boolean = false,
): FieldAppearance = object : FieldAppearance {
    @Composable
    override fun textStyle(properties: FieldProperties, theme: ThemeSnapshot): TextStyle {
        val schema = theme.schema
        val spec = schema.type.spec(TypeScale.Body)
        return TextStyle(
            color = schema.ink(if (properties.enabled) Ink.Strong else Ink.Muted).color,
            fontSize = spec.sizeSp.sp,
            lineHeight = spec.lineSp.sp,
            fontWeight = spec.weight.toFontWeight(),
        )
    }

    @Composable
    override fun cursor(properties: FieldProperties, theme: ThemeSnapshot): Brush =
        SolidColor(theme.schema.line(if (properties.error) Line.Danger else Line.Focus).color)

    @Composable
    override fun Content(
        properties: FieldProperties,
        state: PressState,
        theme: ThemeSnapshot,
        feedback: ComposeFeedback,
        slots: FieldSlots,
    ) {
        val schema = theme.schema
        val radius = if (pill) schema.shapes.pill.dp else schema.shapes.control.dp
        val shape = RoundedCornerShape(radius)
        val fill = fillRole?.let { schema.fill(it).color } ?: Color.Transparent
        val borderColor = when {
            properties.error -> schema.line(Line.Danger).color
            state.focused -> schema.line(Line.Focus).color
            else -> schema.line(Line.Regular).color
        }
        val borderWidth = if (state.focused || properties.error) 1.5.dp else 1.dp
        Row(
            Modifier
                .alpha(if (properties.enabled) 1f else 0.5f)
                .defaultMinSize(minHeight = schema.density.control.dp)
                .clip(shape)
                .background(fill)
                .then(if (bordered) Modifier.border(borderWidth, borderColor, shape) else Modifier)
                .padding(horizontal = schema.density.padX.dp, vertical = (schema.density.gap * 0.75f).dp),
            horizontalArrangement = Arrangement.spacedBy(schema.density.gap.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slots.leading?.invoke()
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (properties.empty) slots.placeholder?.invoke()
                slots.editor()
            }
            slots.trailing?.invoke()
        }
    }
}

val SchemaField: FieldAppearance = schemaFieldAppearance(Fill.Sunken, bordered = true)
val SchemaSearchField: FieldAppearance = schemaFieldAppearance(Fill.Sunken, bordered = true, pill = true)
val SchemaComposerField: FieldAppearance = schemaFieldAppearance(Fill.Surface, bordered = true)
val SchemaNakedField: FieldAppearance = schemaFieldAppearance(null, bordered = false)

private fun schemaCardAppearance(fillRole: FillRole, lineRole: LineRole): CardAppearance = object : CardAppearance {
    @Composable
    override fun Content(
        properties: CardProperties,
        state: PressState,
        theme: ThemeSnapshot,
        feedback: ComposeFeedback,
        slots: CardSlots,
    ) {
        val schema = theme.schema
        val radius = schema.shapes.card.dp
        val shape = RoundedCornerShape(radius)
        val fill = when {
            properties.selected -> schema.fill(Fill.Selected).color
            properties.interactive && state.hovered -> schema.fill(Fill.Hover).color
            else -> schema.fill(fillRole).color
        }
        val borderColor = if (properties.selected) schema.line(Line.Accent).color else schema.line(lineRole).color
        Column(
            Modifier
                .alpha(if (properties.enabled) 1f else 0.5f)
                .clip(shape)
                .background(fill)
                .border(1.dp, borderColor, shape)
                .focusRing(state.focusVisible, schema.line(Line.Focus).color, schema.density.focusRing.dp, radius)
                .padding(schema.density.padX.dp),
            verticalArrangement = Arrangement.spacedBy(schema.density.gap.dp),
        ) {
            slots.content(this)
        }
    }
}

val SchemaCard: CardAppearance = schemaCardAppearance(Fill.Surface, Line.Subtle)
val SchemaRaisedCard: CardAppearance = schemaCardAppearance(Fill.Raised, Line.Regular)
val SchemaInsetCard: CardAppearance = schemaCardAppearance(Fill.Sunken, Line.Subtle)

private fun schemaBarAppearance(topDivider: Boolean, bottomDivider: Boolean): BarAppearance = object : BarAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BarSlots) {
        val schema = theme.schema
        val divider = schema.line(Line.Subtle).color
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = schema.density.row.dp)
                .background(schema.fill(Fill.Surface).color)
                .drawWithContent {
                    drawContent()
                    val stroke = 1.dp.toPx()
                    if (topDivider) {
                        drawLine(divider, Offset(0f, stroke / 2f), Offset(size.width, stroke / 2f), strokeWidth = stroke)
                    }
                    if (bottomDivider) {
                        drawLine(divider, Offset(0f, size.height - stroke / 2f), Offset(size.width, size.height - stroke / 2f), strokeWidth = stroke)
                    }
                }
                .padding(horizontal = schema.density.padX.dp, vertical = (schema.density.gap * 0.5f).dp),
            horizontalArrangement = Arrangement.spacedBy(schema.density.gap.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slots.content(this)
        }
    }
}

val SchemaTopBar: BarAppearance = schemaBarAppearance(topDivider = false, bottomDivider = true)
val SchemaBottomBar: BarAppearance = schemaBarAppearance(topDivider = true, bottomDivider = false)

val SchemaStripStateView: StateViewAppearance = object : StateViewAppearance {
    @Composable
    override fun Content(properties: ViewState, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: StateViewSlots) {
        val schema = theme.schema
        val shape = RoundedCornerShape(schema.shapes.control.dp)
        val fill = when (properties) {
            ViewState.Failed -> schema.fill(Fill.DangerSoft).color
            ViewState.Stale -> schema.fill(Fill.WarnSoft).color
            else -> schema.fill(Fill.Surface).color
        }
        val line = when (properties) {
            ViewState.Failed -> schema.line(Line.Danger).color
            else -> schema.line(Line.Subtle).color
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(fill)
                .border(1.dp, line, shape)
                .padding(horizontal = schema.density.padX.dp, vertical = schema.density.gap.dp),
            horizontalArrangement = Arrangement.spacedBy(schema.density.gap.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) { slots.reason() }
            slots.action?.invoke()
        }
    }
}

private fun schemaItemAppearance(pill: Boolean): ItemAppearance = object : ItemAppearance {
    @Composable
    override fun Content(
        properties: ItemProperties,
        state: PressState,
        theme: ThemeSnapshot,
        feedback: ComposeFeedback,
        slots: ItemSlots,
    ) {
        val schema = theme.schema
        val radius = if (pill) schema.shapes.pill.dp else schema.shapes.control.dp
        val shape = RoundedCornerShape(radius)
        val fill = when {
            properties.selected -> schema.fill(Fill.Selected).color
            state.hovered -> schema.fill(Fill.Hover).color
            else -> schema.fill(Fill.Surface).color
        }
        val line = if (properties.selected) schema.line(Line.Accent).color else schema.line(Line.Subtle).color
        Row(
            Modifier
                .alpha(if (properties.enabled) 1f else 0.45f)
                .sizeIn(minHeight = schema.density.control.dp)
                .clip(shape)
                .background(fill)
                .border(1.dp, line, shape)
                .focusRing(state.focusVisible, schema.line(Line.Focus).color, schema.density.focusRing.dp, radius)
                .padding(horizontal = schema.density.padX.dp, vertical = (schema.density.gap * 0.5f).dp),
            horizontalArrangement = Arrangement.spacedBy(schema.density.gap.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slots.icon?.invoke()
            slots.content()
        }
    }
}

val SchemaSegmentItem: ItemAppearance = schemaItemAppearance(pill = false)
val SchemaChipItem: ItemAppearance = schemaItemAppearance(pill = true)

private fun schemaBadgeAppearance(fillRole: FillRole, lineRole: LineRole): BadgeAppearance = object : BadgeAppearance {
    @Composable
    override fun Content(properties: Unit, state: Unit, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: BadgeSlots) {
        val schema = theme.schema
        val shape = RoundedCornerShape(schema.shapes.pill.dp)
        Row(
            Modifier
                .clip(shape)
                .background(schema.fill(fillRole).color)
                .border(1.dp, schema.line(lineRole).color, shape)
                .padding(horizontal = (schema.density.gap * 1.1f).dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slots.content()
        }
    }
}

val SchemaBadge: BadgeAppearance = schemaBadgeAppearance(Fill.Surface, Line.Subtle)
val SchemaOkBadge: BadgeAppearance = schemaBadgeAppearance(Fill.OkSoft, Line.Subtle)
val SchemaWarnBadge: BadgeAppearance = schemaBadgeAppearance(Fill.WarnSoft, Line.Subtle)
val SchemaDangerBadge: BadgeAppearance = schemaBadgeAppearance(Fill.DangerSoft, Line.Danger)

val SchemaText: TextAppearance = object : TextAppearance {
    @Composable
    override fun style(role: TextRole?, ink: InkRole?, theme: ThemeSnapshot): TextStyle {
        val schema = theme.schema
        val resolvedRole = role ?: TextRole(TypeScale.Body)
        val spec = schema.type.spec(resolvedRole.scale)
        val weight = if (resolvedRole.weight == TypeWeight.Regular) spec.weight else resolvedRole.weight
        val family = if (resolvedRole.face == TypeFace.Code) FontFamily.Monospace else FontFamily.SansSerif
        return TextStyle(
            color = schema.ink(ink ?: Ink.Text).color,
            fontSize = spec.sizeSp.sp,
            lineHeight = spec.lineSp.sp,
            letterSpacing = spec.trackingEm.em,
            fontWeight = weight.toFontWeight(),
            fontFamily = family,
        )
    }

    @Composable
    override fun selection(theme: ThemeSnapshot): TextSelectionColors = TextSelectionColors(
        handleColor = theme.schema.fill(Fill.Accent).color,
        backgroundColor = theme.schema.fill(Fill.Selected).color,
    )
}

val SchemaIcon: IconAppearance = object : IconAppearance {
    @Composable
    override fun tint(ink: InkRole?, theme: ThemeSnapshot): Color =
        ink?.let { theme.schema.ink(it).color } ?: Color.Unspecified
}

fun StandardAppearances(): Appearances = Appearances(
    Appearance.Button provides SchemaButton,
    Appearance.Field provides SchemaField,
    Appearance.Badge provides SchemaBadge,
    Appearance.Text provides SchemaText,
    Appearance.Icon provides SchemaIcon,
    Appearance.Card provides SchemaCard,
    Appearance.Bar provides SchemaTopBar,
    Appearance.StateView provides SchemaStripStateView,
    Appearance.Tab provides SchemaSegmentItem,
    Appearance.Chip provides SchemaChipItem,
)

object Look {
    val PrimaryButton: ButtonAppearance = themed(Appearance.PrimaryButton)
    val QuietButton: ButtonAppearance = themed(Appearance.QuietButton)
    val DangerButton: ButtonAppearance = themed(Appearance.DangerButton)
    val IconButton: ButtonAppearance = themed(Appearance.IconButton)
    val SearchField: FieldAppearance = themedField(Appearance.SearchField)
    val ComposerField: FieldAppearance = themedField(Appearance.ComposerField)
    val NakedField: FieldAppearance = themedField(Appearance.NakedField)
    val Card: CardAppearance = themed(Appearance.Card)
    val RaisedCard: CardAppearance = themed(Appearance.RaisedCard)
    val InsetCard: CardAppearance = themed(Appearance.InsetCard)
    val TopBar: BarAppearance = themed(Appearance.TopBar)
    val BottomBar: BarAppearance = themed(Appearance.BottomBar)
    val StripStateView: StateViewAppearance = themed(Appearance.StripStateView)
    val SegmentItem: ItemAppearance = themed(Appearance.SegmentItem)
    val ChipItem: ItemAppearance = themed(Appearance.ChipItem)
    val OkBadge: BadgeAppearance = themed(Appearance.OkBadge)
    val WarnBadge: BadgeAppearance = themed(Appearance.WarnBadge)
    val DangerBadge: BadgeAppearance = themed(Appearance.DangerBadge)
}
