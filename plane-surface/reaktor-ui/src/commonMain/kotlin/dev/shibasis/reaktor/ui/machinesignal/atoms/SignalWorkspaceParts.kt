package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.TextRole
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes
import dev.shibasis.reaktor.ui.machinesignal.surface.SignalTypography
import kotlinx.coroutines.delay

enum class SignalCopyPhase { Idle, Copied }

/** Control-state machine for transient one-click clipboard copy confirmation. */
object SignalCopyMachine : StateMachine<SignalCopyPhase>(
    states = SignalCopyPhase.entries,
    entry = setOf(SignalCopyPhase.Idle),
    name = "SignalCopyMachine",
) {
    val copy by move(setOf(SignalCopyPhase.Idle, SignalCopyPhase.Copied), into = SignalCopyPhase.Copied)
    val reset by move(SignalCopyPhase.Copied, into = SignalCopyPhase.Idle)
}

@Composable
internal fun signalTextStyle(
    role: TextRole,
    ink: InkRole = Ink.Text,
    tabular: Boolean = false,
    align: TextAlign = TextAlign.Unspecified,
): TextStyle {
    val base = SignalTypography.style(role, ink, LocalThemeSnapshot.current)
    val features = if (tabular) appendTabularFeatures(base.fontFeatureSettings) else base.fontFeatureSettings
    return base.copy(fontFeatureSettings = features, textAlign = align)
}

internal fun appendTabularFeatures(existing: String?): String = when {
    existing.isNullOrBlank() -> "tnum"
    existing.contains("tnum") -> existing
    else -> "$existing,tnum"
}

@Composable
internal fun SignalText(
    text: String,
    modifier: Modifier = Modifier,
    role: TextRole = Type.Body,
    ink: InkRole = Ink.Text,
    tabular: Boolean = false,
    align: TextAlign = TextAlign.Unspecified,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = signalTextStyle(role = role, ink = ink, tabular = tabular, align = align),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun SignalChevron(
    expanded: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 10.dp,
) {
    val degrees by animateFloatAsState(if (expanded) 90f else 0f)
    Canvas(modifier.size(size)) {
        val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(this@Canvas.size.width * 0.34f, this@Canvas.size.height * 0.22f)
            lineTo(this@Canvas.size.width * 0.68f, this@Canvas.size.height * 0.50f)
            lineTo(this@Canvas.size.width * 0.34f, this@Canvas.size.height * 0.78f)
        }
        rotate(degrees = degrees) {
            drawPath(path = path, color = tint, style = stroke)
        }
    }
}

@Composable
internal fun rememberSignalCopyInvoker(onCopy: ((String) -> Unit)?): (String) -> Unit {
    val overrideCopy = LocalSignalClipboard.current
    val clipboard = LocalClipboardManager.current
    return remember(onCopy, overrideCopy, clipboard) {
        { value ->
            when {
                onCopy != null -> onCopy(value)
                overrideCopy != null -> overrideCopy(value)
                else -> clipboard.setText(AnnotatedString(value))
            }
        }
    }
}

@Composable
internal fun SignalCopyAction(
    text: String,
    modifier: Modifier = Modifier,
    onCopy: ((String) -> Unit)? = null,
    idleLabel: String = "Copy",
) {
    val machine = remember { MachineInstance(SignalCopyMachine) }
    var phase by remember { mutableStateOf(machine.state) }
    val invoker = rememberSignalCopyInvoker(onCopy)
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    LaunchedEffect(phase) {
        if (phase == SignalCopyPhase.Copied) {
            delay(COPY_RESET_MILLIS)
            machine.tryFire(SignalCopyMachine.reset)?.let { phase = it }
        }
    }

    val copied = phase == SignalCopyPhase.Copied
    val borderColor = if (copied) colors.ok.copy(alpha = 0.45f) else colors.lineSubtle
    val fillColor = when {
        copied -> colors.ok.copy(alpha = 0.14f)
        hovered -> colors.raisedAlt
        else -> colors.raised
    }
    Box(
        modifier = modifier
            .height(22.dp)
            .clip(MachineSignal.shapes.tight)
            .background(fillColor)
            .border(MachineSignal.Stroke.hairline, borderColor, MachineSignal.shapes.tight)
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable {
                invoker(text)
                machine.tryFire(SignalCopyMachine.copy)?.let { phase = it }
            }
            .padding(horizontal = MachineSignal.Space.s2),
        contentAlignment = Alignment.Center,
    ) {
        SignalText(
            text = if (copied) "Copied" else idleLabel,
            role = Type.Data.strong,
            ink = if (copied) Ink.Ok else Ink.Muted,
            tabular = true,
        )
    }
}

@Composable
internal fun SignalToolbarSegments(
    segments: List<SignalToolbarSegment>,
    selectedId: String?,
    onSelect: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = MachineSignal.colors
    Row(
        modifier = modifier
            .height(28.dp)
            .clip(MachineSignal.shapes.control)
            .background(colors.surfaceAlt)
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control)
            .padding(MachineSignal.Space.s0_5),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_5),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        segments.forEach { segment ->
            ToolbarSegmentButton(
                segment = segment,
                selected = segment.id == selectedId,
                onClick = { onSelect?.invoke(segment.id) },
            )
        }
    }
}

@Composable
private fun ToolbarSegmentButton(
    segment: SignalToolbarSegment,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val fill = when {
        selected -> colors.raised
        hovered -> colors.raised.copy(alpha = 0.55f)
        else -> Color.Transparent
    }
    Row(
        modifier = Modifier
            .height(24.dp)
            .clip(MachineSignal.shapes.tight)
            .background(fill)
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(
            text = segment.label,
            role = if (selected) Type.Label.strong else Type.Label,
            ink = if (selected) Ink.Strong else Ink.Muted,
        )
        segment.count?.let { count ->
            SignalText(text = count.toString(), role = Type.Data.code, ink = Ink.Unknown, tabular = true)
        }
    }
}

@Composable
internal fun SignalToolbarSearch(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MachineSignal.colors
    val textStyle = signalTextStyle(role = Type.Label, ink = Ink.Text)
    Row(
        modifier = modifier
            .width(MachineSignal.Editor.searchControlWidth)
            .height(28.dp)
            .clip(MachineSignal.shapes.control)
            .background(colors.canvas)
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle, MachineSignal.shapes.control)
            .padding(horizontal = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(text = "⌕", role = Type.Label, ink = Ink.Unknown)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                SignalText(text = placeholder, role = Type.Label, ink = Ink.Unknown)
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = textStyle,
                cursorBrush = SolidColor(colors.controlAccent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            SignalText(
                text = "×",
                role = Type.Label.strong,
                ink = Ink.Muted,
                modifier = Modifier
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable { onQueryChange("") }
                    .padding(horizontal = MachineSignal.Space.s0_5),
            )
        }
    }
}

@Composable
internal fun SignalCodeHeader(
    language: String,
    code: String,
    wrapMode: SignalCodeWrapMode,
    onToggleWrap: () -> Unit,
    onCopy: ((String) -> Unit)?,
) {
    val colors = MachineSignal.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .background(colors.surfaceAlt)
            .padding(horizontal = MachineSignal.Space.s2_5),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(
            text = language.ifBlank { "text" },
            role = Type.Data.code,
            ink = Ink.Muted,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WrapModeButton(wrapMode = wrapMode, onClick = onToggleWrap)
            SignalCopyAction(text = code, onCopy = onCopy)
        }
    }
}

@Composable
private fun WrapModeButton(wrapMode: SignalCodeWrapMode, onClick: () -> Unit) {
    val colors = MachineSignal.colors
    val wrapped = wrapMode == SignalCodeWrapMode.Wrap
    Box(
        modifier = Modifier
            .height(22.dp)
            .clip(MachineSignal.shapes.tight)
            .background(if (wrapped) colors.accentSoft else colors.raised)
            .border(
                MachineSignal.Stroke.hairline,
                if (wrapped) colors.accentLine else colors.lineSubtle,
                MachineSignal.shapes.tight,
            )
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = MachineSignal.Space.s2),
        contentAlignment = Alignment.Center,
    ) {
        SignalText(
            text = if (wrapped) "Wrap" else "Scroll",
            role = Type.Data,
            ink = if (wrapped) Ink.Accent else Ink.Muted,
        )
    }
}

private const val COPY_RESET_MILLIS = 1600L
