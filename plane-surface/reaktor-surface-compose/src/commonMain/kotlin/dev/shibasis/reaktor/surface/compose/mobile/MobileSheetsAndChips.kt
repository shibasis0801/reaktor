package dev.shibasis.reaktor.surface.compose.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Detent
import dev.shibasis.reaktor.surface.FeedbackCue
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.Glyph
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Line
import dev.shibasis.reaktor.surface.SurfaceSchema
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.compose.Icon
import dev.shibasis.reaktor.surface.compose.LocalCuePlayer
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.ObservedBackHandler
import dev.shibasis.reaktor.surface.compose.PanelScope
import dev.shibasis.reaktor.surface.compose.Sheet
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.color

private val ChipShape = RoundedCornerShape(percent = 50)
private val SegmentTrackShape = RoundedCornerShape(12.dp)
private val SegmentCellShape = RoundedCornerShape(9.dp)

enum class ThemeChoice(val label: String) {
    System("System"),
    Dark("Dark"),
    Light("Light"),
}

enum class TruthTone(val defaultLabel: String, val ink: Ink) {
    Live("Live", Ink.Ok),
    Source("Source", Ink.Source),
    Inferred("Inferred", Ink.Accent),
    Imported("Imported", Ink.Source),
    Partial("Partial", Ink.Warn),
    Stale("Stale", Ink.Warn),
    Failed("Failed", Ink.Danger),
    Fixture("Fixture", Ink.Muted),
    Unknown("Unknown", Ink.Muted),
}

/**
 * Typed sheet coordinator built on top of [Sheet] and [ObservedBackHandler].
 * Retains the last active sheet value while closing so exit transitions stay populated.
 */
@Composable
fun <S : Any> SheetHost(
    active: S?,
    onDismiss: () -> Unit,
    detents: (S) -> List<Detent> = { listOf(Detent.Fraction(0.75f), Detent.Full) },
    footer: (@Composable (S) -> Unit)? = null,
    content: @Composable PanelScope.(S) -> Unit,
) {
    var retained by remember { mutableStateOf(active) }
    if (active != null) retained = active
    val shown = active ?: retained
    ObservedBackHandler(enabled = active != null, onBack = onDismiss)
    Sheet(
        expanded = active != null,
        onExpandedChange = { expanded -> if (!expanded) onDismiss() },
    ) {
        if (shown != null) {
            Content(
                detents = detents(shown),
                footer = footer?.let { render -> { render(shown) } },
            ) {
                content(shown)
            }
        }
    }
}

/**
 * Semantic status pill driven entirely by [SurfaceSchema] fills, lines, and inks.
 */
@Composable
fun ToneChip(
    label: String,
    ink: Ink,
    modifier: Modifier = Modifier,
    leadingGlyph: Glyph? = null,
    onClick: (() -> Unit)? = null,
) {
    val schema = LocalThemeSnapshot.current.schema
    val fill = schema.toneFill(ink)
    val border = schema.toneBorder(ink)
    val interactive = if (onClick != null) {
        modifier
            .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp)
            .clip(ChipShape)
            .clickable(role = Role.Button, onClick = onClick)
    } else {
        modifier.clip(ChipShape)
    }
    Row(
        interactive
            .background(fill)
            .border(1.dp, border, ChipShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingGlyph != null) {
            Icon(glyph = leadingGlyph, modifier = Modifier.size(13.dp), ink = ink)
        }
        Text(label, role = Type.Caption.strong, ink = ink, lines = 1)
    }
}

/**
 * Provenance pill showing an honest status dot alongside its label.
 */
@Composable
fun TruthChip(
    tone: TruthTone,
    modifier: Modifier = Modifier,
    label: String = tone.defaultLabel,
) {
    val schema = LocalThemeSnapshot.current.schema
    val fill = schema.toneFill(tone.ink)
    val border = schema.toneBorder(tone.ink)
    Row(
        modifier
            .clip(ChipShape)
            .background(fill)
            .border(1.dp, border, ChipShape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(schema.ink(tone.ink).color))
        Text(label, role = Type.Caption.strong, ink = tone.ink, lines = 1)
    }
}

/**
 * Touch-sized System / Dark / Light segmented theme selector.
 */
@Composable
fun ThemeChoiceSelector(
    selected: ThemeChoice,
    onSelect: (ThemeChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val schema = LocalThemeSnapshot.current.schema
    val cue = LocalCuePlayer.current
    Row(
        modifier
            .fillMaxWidth()
            .clip(SegmentTrackShape)
            .background(schema.fill(Fill.Sunken).color)
            .border(1.dp, schema.line(Line.Subtle).color, SegmentTrackShape)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeChoice.entries.forEach { option ->
            val chosen = option == selected
            Box(
                Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = MinTouchTargetDp.dp)
                    .clip(SegmentCellShape)
                    .background(if (chosen) schema.fill(Fill.Raised).color else Color.Transparent)
                    .selectable(
                        selected = chosen,
                        role = Role.Tab,
                        onClick = {
                            if (!chosen) {
                                cue(FeedbackCue.Selection)
                                onSelect(option)
                            }
                        },
                    )
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option.label,
                    role = if (chosen) Type.Label.strong else Type.Label,
                    ink = if (chosen) Ink.Strong else Ink.Muted,
                    lines = 1,
                )
            }
        }
    }
}

private fun SurfaceSchema.toneFill(ink: Ink): Color = when (ink) {
    Ink.Ok -> fill(Fill.OkSoft).color
    Ink.Warn -> fill(Fill.WarnSoft).color
    Ink.Danger -> fill(Fill.DangerSoft).color
    Ink.Accent, Ink.Busy, Ink.Source -> fill(Fill.AccentSoft).color
    else -> fill(Fill.Raised).color
}

private fun SurfaceSchema.toneBorder(ink: Ink): Color = when (ink) {
    Ink.Danger -> line(Line.Danger).color
    Ink.Accent, Ink.Busy, Ink.Source -> line(Line.Accent).color
    else -> line(Line.Subtle).color
}
