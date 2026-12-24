package dev.shibasis.reaktor.ui.machinesignal.atoms

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes
import kotlinx.coroutines.delay

enum class SignalInspectorMode { Closed, Open, Pinned }

/** Control-state machine governing inspector visibility and pin lock transitions. */
object SignalInspectorMachine : StateMachine<SignalInspectorMode>(
    states = SignalInspectorMode.entries,
    entry = setOf(SignalInspectorMode.Closed),
    name = "SignalInspectorMachine",
) {
    val open by move(SignalInspectorMode.Closed, into = SignalInspectorMode.Open)
    val pin by move(SignalInspectorMode.Open, into = SignalInspectorMode.Pinned)
    val unpin by move(SignalInspectorMode.Pinned, into = SignalInspectorMode.Open)
    val close by move(setOf(SignalInspectorMode.Open, SignalInspectorMode.Pinned), into = SignalInspectorMode.Closed)
}

@Immutable
data class SignalInspectorState(
    val mode: SignalInspectorMode = SignalInspectorMode.Closed,
    val collapsedSections: Set<String> = emptySet(),
) {
    val isVisible: Boolean get() = mode != SignalInspectorMode.Closed
    val isPinned: Boolean get() = mode == SignalInspectorMode.Pinned

    fun open(): SignalInspectorState {
        val next = SignalInspectorMachine.next(mode, SignalInspectorMachine.open) ?: mode
        return copy(mode = next)
    }

    fun togglePin(): SignalInspectorState {
        val move = if (mode == SignalInspectorMode.Pinned) SignalInspectorMachine.unpin else SignalInspectorMachine.pin
        val next = SignalInspectorMachine.next(mode, move) ?: mode
        return copy(mode = next)
    }

    fun close(): SignalInspectorState {
        val next = SignalInspectorMachine.next(mode, SignalInspectorMachine.close) ?: mode
        return copy(mode = next)
    }

    fun toggleSection(sectionId: String): SignalInspectorState =
        if (sectionId in collapsedSections) {
            copy(collapsedSections = collapsedSections - sectionId)
        } else {
            copy(collapsedSections = collapsedSections + sectionId)
        }

    fun isSectionExpanded(sectionId: String): Boolean = sectionId !in collapsedSections
}

@Immutable
data class SignalInspectorHeaderConfig(
    val title: String,
    val subtitle: String = "",
    val badgeLabel: String? = null,
    val badgeTone: InkRole = Ink.Muted,
    val mode: SignalInspectorMode = SignalInspectorMode.Open,
    val onTogglePin: (() -> Unit)? = null,
    val onClose: (() -> Unit)? = null,
)

@Immutable
data class SignalFact(
    val label: String,
    val value: String,
    val ink: InkRole = Ink.Text,
    val mono: Boolean = true,
    val copyable: Boolean = true,
)

@Composable
fun SignalInspectorPanel(
    modifier: Modifier = Modifier,
    width: Dp = MachineSignal.Inspector.defaultWidth,
    header: @Composable () -> Unit,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MachineSignal.colors
    Column(
        modifier = modifier
            .width(width)
            .fillMaxHeight()
            .background(colors.surface)
            .drawBehind {
                drawLine(
                    color = colors.lineSubtle,
                    start = Offset(0f, 0f),
                    end = Offset(0f, size.height),
                    strokeWidth = MachineSignal.Stroke.hairline.toPx(),
                )
            },
    ) {
        header()
        Box(Modifier.fillMaxWidth().height(MachineSignal.Stroke.hairline).background(colors.lineSubtle))
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(MachineSignal.Space.s3),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
            content = content,
        )
        if (footer != null) {
            footer()
        }
    }
}

@Composable
fun SignalInspectorHeader(
    config: SignalInspectorHeaderConfig,
    modifier: Modifier = Modifier,
) {
    val pinned = config.mode == SignalInspectorMode.Pinned
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2_5),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_5)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SignalText(
                    text = config.title,
                    role = Type.Title4.strong,
                    ink = Ink.Strong,
                    modifier = Modifier.weight(1f, fill = false),
                )
                config.badgeLabel?.let { label ->
                    SignalPill(label = label, tone = config.badgeTone, mono = true)
                }
            }
            if (config.subtitle.isNotBlank()) {
                SignalText(text = config.subtitle, role = Type.Meta, ink = Ink.Muted)
            }
        }
        config.onTogglePin?.let { togglePin ->
            InspectorIconButton(glyph = if (pinned) "●" else "○", active = pinned, onClick = togglePin)
        }
        config.onClose?.let { close ->
            InspectorIconButton(glyph = "×", active = false, onClick = close)
        }
    }
}

@Composable
fun SignalFactGrid(
    facts: List<SignalFact>,
    modifier: Modifier = Modifier,
    labelWidth: Dp = MachineSignal.Column.w112,
    onCopy: ((String) -> Unit)? = null,
) {
    val invoker = rememberSignalCopyInvoker(onCopy)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s0_5)) {
        facts.forEach { fact ->
            SignalFactRow(fact = fact, labelWidth = labelWidth, onCopy = invoker)
        }
    }
}

@Composable
private fun SignalFactRow(
    fact: SignalFact,
    labelWidth: Dp,
    onCopy: (String) -> Unit,
) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val machine = remember(fact.label, fact.value) { MachineInstance(SignalCopyMachine) }
    var copyPhase by remember(fact.label, fact.value) { mutableStateOf(machine.state) }

    LaunchedEffect(copyPhase) {
        if (copyPhase == SignalCopyPhase.Copied) {
            delay(FACT_COPY_RESET_MILLIS)
            machine.tryFire(SignalCopyMachine.reset)?.let { copyPhase = it }
        }
    }

    val copied = copyPhase == SignalCopyPhase.Copied
    val clickMod = if (fact.copyable) {
        Modifier.pointerHoverIcon(PointerIcon.Hand).clickable {
            onCopy(fact.value)
            machine.tryFire(SignalCopyMachine.copy)?.let { copyPhase = it }
        }
    } else {
        Modifier
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 24.dp)
            .clip(MachineSignal.shapes.tight)
            .background(if (hovered && fact.copyable) colors.rowHover else Color.Transparent)
            .hoverable(interaction)
            .then(clickMod)
            .padding(horizontal = MachineSignal.Space.s1_5, vertical = MachineSignal.Space.s0_5),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SignalText(text = fact.label, role = Type.Meta, ink = Ink.Muted, modifier = Modifier.width(labelWidth))
        SignalText(
            text = fact.value,
            role = if (fact.mono) Type.Data.code else Type.Label,
            ink = fact.ink,
            tabular = true,
            modifier = Modifier.weight(1f),
        )
        if (copied) {
            SignalText(text = "Copied", role = Type.Micro.strong, ink = Ink.Ok)
        } else if (hovered && fact.copyable) {
            SignalText(text = "Copy", role = Type.Micro, ink = Ink.Unknown)
        }
    }
}

@Composable
fun SignalInspectorSection(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    expanded: Boolean = true,
    onToggle: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var localExpanded by remember(title, expanded) { mutableStateOf(expanded) }
    val isOpen = if (onToggle != null) expanded else localExpanded
    val toggleAction = onToggle ?: { localExpanded = !localExpanded }
    val colors = MachineSignal.colors

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .clip(MachineSignal.shapes.tight)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(onClick = toggleAction)
                .padding(horizontal = MachineSignal.Space.s1),
            horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SignalChevron(expanded = isOpen, tint = colors.textMuted, size = 10.dp)
            SignalText(text = title, role = Type.Meta.strong, ink = Ink.Strong, modifier = Modifier.weight(1f))
            count?.let { total -> SignalPill(label = total.toString(), tone = Ink.Muted, mono = true) }
        }
        if (isOpen) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = MachineSignal.Space.s1),
                verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
                content = content,
            )
        }
    }
}

@Composable
fun SignalActionFooter(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MachineSignal.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surfaceAlt)
            .drawBehind {
                drawLine(
                    color = colors.lineSubtle,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = MachineSignal.Stroke.hairline.toPx(),
                )
            }
            .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun InspectorIconButton(glyph: String, active: Boolean, onClick: () -> Unit) {
    val colors = MachineSignal.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val fill = when {
        active -> colors.accentSoft
        hovered -> colors.raised
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(MachineSignal.shapes.tight)
            .background(fill)
            .border(
                MachineSignal.Stroke.hairline,
                if (active) colors.accentLine else Color.Transparent,
                MachineSignal.shapes.tight,
            )
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SignalText(text = glyph, role = Type.Label.strong, ink = if (active) Ink.Accent else Ink.Muted)
    }
}

private const val FACT_COPY_RESET_MILLIS = 1400L
