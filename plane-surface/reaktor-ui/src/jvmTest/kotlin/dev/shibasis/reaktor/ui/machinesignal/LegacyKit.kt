package dev.shibasis.reaktor.ui.machinesignal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun LegacySignalButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: SignalTone = SignalTone.Secondary,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
) {
    val (interaction, hovered) = rememberHover()
    val editor = ((dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot.current as? MachineSignalSnapshot)?.variant == MachineSignalVariant.Editor)
    Box(
        modifier
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { role = Role.Button; if (!enabled) disabled() },
        contentAlignment = Alignment.Center,
    ) {
        val specular = tone == SignalTone.Primary && enabled && workspaceColor(MachineSignal.Bg0).luminance() < 0.5f
        Row(
            Modifier
                .height(if (editor) MachineSignal.Editor.controlHeight else MachineSignal.Metrics.buttonHeight)
                .pointerHoverIcon(PointerIcon.Hand)
                .clip(MachineSignal.Shape.Control)
                .background(
                    when {
                        !enabled -> Color.Transparent
                        hovered -> workspaceColor(tone.hover)
                        else -> workspaceColor(tone.fill)
                    },
                    MachineSignal.Shape.Control,
                )
                .then(
                    if (specular) Modifier.drawWithContent {
                        drawContent()
                        val stroke = MachineSignal.Stroke.hairline.toPx()
                        drawLine(
                            color = Color.White.copy(alpha = 0.16f),
                            start = Offset(stroke, stroke / 2f),
                            end = Offset(size.width - stroke, stroke / 2f),
                            strokeWidth = stroke,
                        )
                    } else Modifier,
                )
                .border(1.dp, when {
                    editor && tone == SignalTone.Ghost -> Color.Transparent
                    !enabled -> workspaceColor(MachineSignal.Line1)
                    tone == SignalTone.Ghost -> Color.Transparent
                    else -> workspaceColor(tone.line)
                }, MachineSignal.Shape.Control)
                .padding(
                    horizontal = if (editor) MachineSignal.Space.s2 else if (tone == SignalTone.Ghost) {
                        MachineSignal.Metrics.ghostPaddingX
                    } else {
                        MachineSignal.Metrics.buttonPaddingX
                    },
                ),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Metrics.buttonGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading?.invoke()
            SignalText(
                text = label,
                color = if (!enabled) MachineSignal.Text4 else if (tone == SignalTone.Primary) {
                    (dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot.current as? MachineSignalSnapshot)?.colors?.onAccent ?: Color.White
                } else tone.text,
                size = if (editor) MachineSignal.Editor.label else MachineSignal.Type.control,
                weight = if (tone == SignalTone.Primary || tone == SignalTone.Danger) {
                    FontWeight.SemiBold
                } else {
                    FontWeight.Medium
                },
            )
        }
    }
}

@Composable
fun LegacySubTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    count: Int? = null,
) = Column(
    modifier
        .width(IntrinsicSize.Max)
        .height(if (((dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot.current as? MachineSignalSnapshot)?.variant == MachineSignalVariant.Editor)) MachineSignal.Editor.documentTabHeight else MachineSignal.Metrics.subTabHeight)
        .background(Color.Transparent)
        .clickable(role = Role.Tab, onClick = onClick)
        .semantics { this.selected = selected; this.role = Role.Tab }
        .padding(
            start = MachineSignal.Metrics.subTabPaddingX,
            end = MachineSignal.Metrics.subTabPaddingX,
            top = MachineSignal.Metrics.subTabPaddingTop,
        ),
    verticalArrangement = Arrangement.spacedBy(MachineSignal.Metrics.subTabGap),
) {
    Row(
        Modifier.weight(1f),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(
            text = label,
            color = if (selected) MachineSignal.Text1 else MachineSignal.Text3,
            size = if (((dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot.current as? MachineSignalSnapshot)?.variant == MachineSignalVariant.Editor)) MachineSignal.Editor.label else MachineSignal.Type.label,
            weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
        if (count != null && count > 0) {
            SignalText(count.toString(), color = MachineSignal.Text4, size = MachineSignal.Type.dataMicro, mono = true)
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(MachineSignal.Metrics.subTabUnderlineHeight)
            .background(if (selected) workspaceColor(MachineSignal.Accent) else Color.Transparent),
    )
}

@Composable
fun LegacySignalContextMenu(
    actions: List<SignalAction>,
    expanded: Boolean,
    onDismiss: () -> Unit,
) {
    if (actions.isEmpty()) return
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(MachineSignal.Editor.controlRadius),
        containerColor = (dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot.current as? MachineSignalSnapshot)?.colors?.menu ?: MachineSignal.Bg2,
        tonalElevation = 0.dp,
        shadowElevation = MachineSignal.Space.s4,
    ) {
        actions.forEach { action ->
            DropdownMenuItem(
                enabled = action.enabled,
                onClick = { onDismiss(); action.onInvoke() },
                modifier = Modifier.height(MachineSignal.Space.s6).testTag(action.id ?: "signal-action-${action.label}"),
                text = {
                    SignalText(
                        action.label,
                        color = if (action.enabled) MachineSignal.Text2 else MachineSignal.Text4,
                        size = MachineSignal.Type.caption,
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LegacyMachineSignalTooltip(
    text: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        state = rememberTooltipState(),
        modifier = modifier,
        focusable = false,
        tooltip = { LegacyTooltipFrame(text) },
        content = content,
    )
}

@Composable
fun LegacyTooltipFrame(text: String) = Box(
    Modifier.widthIn(max = MachineSignal.Editor.navigatorWidth)
        .background(MachineSignal.Editor.Raised, MachineSignal.Shape.Tight)
        .border(MachineSignal.Space.s1 / 4, MachineSignal.Editor.Line, MachineSignal.Shape.Tight)
        .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2),
) {
    Text(
        text = text,
        color = MachineSignal.Editor.Body,
        fontFamily = LocalMachineSignalFonts.current.ui,
        fontSize = MachineSignal.Editor.label,
        lineHeight = MachineSignal.Editor.label * MachineSignal.Editor.lineHeight,
    )
}


@Composable
fun LegacySignalRow(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        modifier
            .fillMaxWidth()
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .background(rowSurface(selected, hovered))
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (accent != null) StatusDot(accent)
        content()
    }
}

data class SignalAction(val label: String, val enabled: Boolean = true, val id: String? = null, val onInvoke: () -> Unit)

fun rowSurface(selected: Boolean, hovered: Boolean): Color = when {
    selected -> MachineSignal.SelectedSoft
    hovered -> MachineSignal.Bg2
    else -> Color.Transparent
}

@Composable
fun rememberHover(): Pair<MutableInteractionSource, Boolean> {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    return interaction to hovered
}

val machineSignalColorScheme = darkColorScheme(
    primary = MachineSignal.Accent,
    onPrimary = MachineSignal.Text1,
    primaryContainer = MachineSignal.Bg3,
    onPrimaryContainer = MachineSignal.AccentText,
    secondary = MachineSignal.Signal,
    onSecondary = MachineSignal.Bg0,
    background = MachineSignal.Bg0,
    onBackground = MachineSignal.Text1,
    surface = MachineSignal.Bg1,
    onSurface = MachineSignal.Text1,
    surfaceVariant = MachineSignal.Bg2,
    onSurfaceVariant = MachineSignal.Text2,
    error = MachineSignal.Status.Error,
    onError = MachineSignal.Text1,
    outline = MachineSignal.Line2,
    outlineVariant = MachineSignal.Line1,
)
