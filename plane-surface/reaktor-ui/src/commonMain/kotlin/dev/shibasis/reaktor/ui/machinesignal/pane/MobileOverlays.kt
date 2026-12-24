package dev.shibasis.reaktor.ui.machinesignal.pane

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Detent
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.Glyph
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Line
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.compose.Button
import dev.shibasis.reaktor.surface.compose.Card
import dev.shibasis.reaktor.surface.compose.Icon
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.Look
import dev.shibasis.reaktor.surface.compose.ObservedBackHandler
import dev.shibasis.reaktor.surface.compose.Sheet
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.TextField
import dev.shibasis.reaktor.surface.compose.color
import dev.shibasis.reaktor.surface.compose.mobile.MinTouchTargetDp
import dev.shibasis.reaktor.surface.compose.mobile.ToneChip

private val CardShape = RoundedCornerShape(14.dp)

@Immutable
data class CommandPaletteItem(
    val id: String,
    val section: String,
    val title: String,
    val subtitle: String? = null,
    val glyph: Glyph = Glyphs.Search,
    val tone: Ink = Ink.Muted,
    val runnable: Boolean = false,
    val runLabel: String = "Run",
    val onOpen: () -> Unit,
    val onRun: (() -> Unit)? = null,
)

@Immutable
data class DecisionOption(
    val id: String,
    val label: String,
    val detail: String? = null,
    val irreversible: Boolean = false,
)

@Immutable
data class DecisionItem(
    val id: String,
    val title: String,
    val summary: String,
    val urgencyLabel: String = "Needs you",
    val tone: Ink = Ink.Warn,
    val options: List<DecisionOption>,
    val allowCustomInput: Boolean = true,
    val oneWayDoor: Boolean = false,
    val reversibleNote: String? = null,
)

@Immutable
data class DecisionActions(
    val onChoose: (decisionId: String, optionId: String) -> Unit,
    val onCustomSubmit: ((decisionId: String, text: String) -> Unit)? = null,
    val onSnooze: ((decisionId: String) -> Unit)? = null,
    val onDismiss: () -> Unit = {},
)

/**
 * Non-executing Search & Ask command palette.
 * Tapping any row navigates via [CommandPaletteItem.onOpen]; executable items render an explicit
 * trailing Run button (48dp touch target) invoking [CommandPaletteItem.onRun].
 */
@Composable
fun CommandPalette(
    visible: Boolean,
    items: List<CommandPaletteItem>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "Search & Ask",
    placeholder: String = "Search or ask…",
    onAskSubmit: ((String) -> Unit)? = null,
) {
    ObservedBackHandler(enabled = visible, onBack = onDismiss)
    Sheet(expanded = visible, onExpandedChange = { if (!it) onDismiss() }) {
        Content(detents = listOf(Detent.Fraction(0.75f), Detent.Full)) {
            CommandPaletteBody(
                visible = visible,
                items = items,
                title = title,
                placeholder = placeholder,
                onDismiss = onDismiss,
                onAskSubmit = onAskSubmit,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun CommandPaletteBody(
    visible: Boolean,
    items: List<CommandPaletteItem>,
    title: String,
    placeholder: String,
    onDismiss: () -> Unit,
    onAskSubmit: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val queryState = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    val query = queryState.text.toString().trim()
    val filtered = remember(items, query) {
        if (query.isEmpty()) items
        else items.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.section.contains(query, ignoreCase = true) ||
                (it.subtitle?.contains(query, ignoreCase = true) == true)
        }
    }
    LaunchedEffect(visible) {
        if (visible) {
            runCatching { focusRequester.requestFocus() }.getOrNull()
        }
    }
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = 580.dp)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Glyphs.Search, modifier = Modifier.size(18.dp), ink = Ink.Accent)
            Text(title, Modifier.weight(1f).padding(start = 8.dp), role = Type.Title3.strong, ink = Ink.Strong)
            Button(
                onActivate = onDismiss,
                appearance = Look.QuietButton,
                modifier = Modifier.defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp),
            ) {
                Icon(Glyphs.Close, label = "Close palette", modifier = Modifier.size(16.dp), ink = Ink.Muted)
            }
        }
        TextField(
            state = queryState,
            modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).testTag("command-palette-input"),
            appearance = Look.SearchField,
            leading = { Icon(Glyphs.Search, modifier = Modifier.size(16.dp), ink = Ink.Muted) },
            placeholder = { Text(placeholder, ink = Ink.Muted) },
        )
        CommandPaletteList(
            query = query,
            items = filtered,
            onAskSubmit = onAskSubmit,
            onDismiss = onDismiss,
        )
    }
}

@Composable
private fun CommandPaletteList(
    query: String,
    items: List<CommandPaletteItem>,
    onAskSubmit: ((String) -> Unit)?,
    onDismiss: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (query.isNotEmpty() && onAskSubmit != null) {
            Card(
                onActivate = {
                    onAskSubmit(query)
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth().testTag("command-palette-ask"),
            ) {
                Row(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTargetDp.dp).padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Glyphs.Sparkles, modifier = Modifier.size(16.dp), ink = Ink.Accent)
                    Text("Ask: $query", Modifier.weight(1f), role = Type.Label.strong, ink = Ink.Strong, lines = 2)
                }
            }
        }
        val grouped = items.groupBy { it.section }
        grouped.forEach { (section, rows) ->
            Text(section.uppercase(), role = Type.Eyebrow, ink = Ink.Muted, lines = 1)
            rows.forEach { item ->
                CommandPaletteRow(item = item, onDismiss = onDismiss)
            }
        }
    }
}

@Composable
private fun CommandPaletteRow(item: CommandPaletteItem, onDismiss: () -> Unit) {
    val schema = LocalThemeSnapshot.current.schema
    Row(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(schema.fill(Fill.Surface).color)
            .border(1.dp, schema.line(Line.Subtle).color, CardShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .defaultMinSize(minHeight = MinTouchTargetDp.dp)
                .clickable(role = Role.Button) {
                    item.onOpen()
                    onDismiss()
                }
                .testTag("palette-row:${item.id}")
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(item.glyph, modifier = Modifier.size(18.dp), ink = item.tone)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.title, role = Type.Label.strong, ink = Ink.Strong, lines = 1)
                if (!item.subtitle.isNullOrBlank()) {
                    Text(item.subtitle, role = Type.Meta, ink = Ink.Muted, lines = 1)
                }
            }
        }
        val runAction = item.onRun
        if (item.runnable && runAction != null) {
            Button(
                onActivate = {
                    runAction()
                    onDismiss()
                },
                appearance = Look.PrimaryButton,
                modifier = Modifier
                    .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp)
                    .testTag("palette-run:${item.id}"),
            ) {
                Text(item.runLabel, role = Type.Label.strong, ink = Ink.OnAccent, lines = 1)
            }
        }
    }
}

/**
 * Critical-only banner rendered only when [items] is non-empty.
 */
@Composable
fun DecisionBanner(
    items: List<DecisionItem>,
    onOpen: (DecisionItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = items.firstOrNull() ?: return
    val schema = LocalThemeSnapshot.current.schema
    Row(
        modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(schema.fill(Fill.WarnSoft).color)
            .border(1.dp, schema.line(Line.Regular).color, CardShape)
            .clickable(role = Role.Button) { onOpen(primary) }
            .defaultMinSize(minHeight = MinTouchTargetDp.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag("decision-banner"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToneChip(label = "${items.size} ${primary.urgencyLabel}", ink = primary.tone)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(primary.title, role = Type.Label.strong, ink = Ink.Strong, lines = 1)
            Text(primary.summary, role = Type.Meta, ink = Ink.Muted, lines = 1)
        }
        Text("Review", role = Type.Label.strong, ink = Ink.Accent, lines = 1)
    }
}

private data class PendingConfirmation(
    val decisionId: String,
    val optionId: String?,
    val label: String,
    val customText: String? = null,
)

/**
 * Full-context modal bottom sheet for resolving critical decisions.
 * Enforces two-step confirmation for one-way-door / irreversible choices.
 */
@Composable
fun DecisionSheet(
    visible: Boolean,
    items: List<DecisionItem>,
    initialId: String?,
    actions: DecisionActions,
) {
    var selectedIndex by remember(initialId, items.size) {
        val found = items.indexOfFirst { it.id == initialId }.coerceAtLeast(0)
        mutableIntStateOf(found.coerceIn(0, (items.size - 1).coerceAtLeast(0)))
    }
    var pendingConfirm by remember(visible, selectedIndex) { mutableStateOf<PendingConfirmation?>(null) }
    ObservedBackHandler(enabled = visible && items.isNotEmpty(), onBack = actions.onDismiss)
    Sheet(
        expanded = visible && items.isNotEmpty(),
        onExpandedChange = { if (!it) actions.onDismiss() },
    ) {
        Content(detents = listOf(Detent.Fraction(0.75f), Detent.Full)) {
            val item = items.getOrNull(selectedIndex) ?: return@Content
            DecisionSheetBody(
                item = item,
                index = selectedIndex,
                total = items.size,
                pendingConfirm = pendingConfirm,
                onSelectIndex = { selectedIndex = it },
                onPendingChange = { pendingConfirm = it },
                actions = actions,
            )
        }
    }
}

@Composable
private fun DecisionSheetBody(
    item: DecisionItem,
    index: Int,
    total: Int,
    pendingConfirm: PendingConfirmation?,
    onSelectIndex: (Int) -> Unit,
    onPendingChange: (PendingConfirmation?) -> Unit,
    actions: DecisionActions,
) {
    val customState = remember(item.id) { TextFieldState() }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 620.dp)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DecisionHeader(
            total = total,
            index = index,
            onPrev = { if (index > 0) onSelectIndex(index - 1) },
            onNext = { if (index < total - 1) onSelectIndex(index + 1) },
            onClose = actions.onDismiss,
        )
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToneChip(label = item.urgencyLabel, ink = item.tone)
                if (item.oneWayDoor) ToneChip(label = "One-way door", ink = Ink.Danger)
            }
            Text(item.title, role = Type.Title2.strong, ink = Ink.Strong, lines = 3)
            Text(item.summary, role = Type.Body, ink = Ink.Text, lines = 12)
            item.reversibleNote?.let { note ->
                Text(note, role = Type.Meta, ink = Ink.Muted, lines = 3)
            }
            if (pendingConfirm != null && pendingConfirm.decisionId == item.id) {
                DecisionConfirmPanel(
                    confirmation = pendingConfirm,
                    onCancel = { onPendingChange(null) },
                    onConfirm = {
                        if (pendingConfirm.optionId != null) {
                            actions.onChoose(item.id, pendingConfirm.optionId)
                        } else if (pendingConfirm.customText != null) {
                            actions.onCustomSubmit?.invoke(item.id, pendingConfirm.customText)
                        }
                        onPendingChange(null)
                    },
                )
            } else {
                DecisionOptionsList(
                    item = item,
                    customState = customState,
                    onRequestConfirm = onPendingChange,
                    actions = actions,
                )
            }
        }
    }
}

@Composable
private fun DecisionHeader(
    total: Int,
    index: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Decision", Modifier.weight(1f), role = Type.Title3.strong, ink = Ink.Strong)
        if (total > 1) {
            Text("${index + 1} / $total", role = Type.Meta, ink = Ink.Muted)
            Button(
                onActivate = onPrev,
                appearance = Look.QuietButton,
                modifier = Modifier
                    .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp)
                    .testTag("decision-prev"),
            ) {
                Icon(Glyphs.ChevronUp, label = "Previous decision", modifier = Modifier.size(16.dp), ink = Ink.Muted)
            }
            Button(
                onActivate = onNext,
                appearance = Look.QuietButton,
                modifier = Modifier
                    .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp)
                    .testTag("decision-next"),
            ) {
                Icon(Glyphs.ChevronDown, label = "Next decision", modifier = Modifier.size(16.dp), ink = Ink.Muted)
            }
        }
        Button(
            onActivate = onClose,
            appearance = Look.QuietButton,
            modifier = Modifier
                .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp)
                .testTag("decision-close"),
        ) {
            Icon(Glyphs.Close, label = "Close decision", modifier = Modifier.size(16.dp), ink = Ink.Muted)
        }
    }
}

@Composable
private fun DecisionOptionsList(
    item: DecisionItem,
    customState: androidx.compose.foundation.text.input.TextFieldState,
    onRequestConfirm: (PendingConfirmation) -> Unit,
    actions: DecisionActions,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item.options.forEach { option ->
            val needsConfirm = item.oneWayDoor || option.irreversible
            Card(
                onActivate = {
                    if (needsConfirm) {
                        onRequestConfirm(PendingConfirmation(item.id, option.id, option.label))
                    } else {
                        actions.onChoose(item.id, option.id)
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag("decision-option:${option.id}"),
            ) {
                Column(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTargetDp.dp).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(option.label, role = Type.Label.strong, ink = Ink.Strong, lines = 2)
                    if (!option.detail.isNullOrBlank()) {
                        Text(option.detail, role = Type.Meta, ink = Ink.Muted, lines = 3)
                    }
                }
            }
        }
        if (item.allowCustomInput && actions.onCustomSubmit != null) {
            TextField(
                state = customState,
                modifier = Modifier.fillMaxWidth().testTag("decision-custom-input"),
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 4),
                placeholder = { Text("Or write a custom direction…", ink = Ink.Muted) },
            )
            val customText = customState.text.toString().trim()
            Button(
                onActivate = {
                    if (customText.isNotEmpty()) {
                        if (item.oneWayDoor) {
                            onRequestConfirm(PendingConfirmation(item.id, null, customText, customText))
                        } else {
                            actions.onCustomSubmit.invoke(item.id, customText)
                        }
                    }
                },
                enabled = customText.isNotEmpty(),
                appearance = Look.PrimaryButton,
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTargetDp.dp),
            ) {
                Text("Submit custom choice", role = Type.Label.strong, ink = Ink.OnAccent)
            }
        }
        actions.onSnooze?.let { snooze ->
            Button(
                onActivate = {
                    snooze(item.id)
                    actions.onDismiss()
                },
                appearance = Look.QuietButton,
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTargetDp.dp),
            ) {
                Text("Not now", role = Type.Label, ink = Ink.Muted)
            }
        }
    }
}

@Composable
private fun DecisionConfirmPanel(
    confirmation: PendingConfirmation,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val schema = LocalThemeSnapshot.current.schema
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(schema.fill(Fill.DangerSoft).color)
            .border(1.dp, schema.line(Line.Danger).color, CardShape)
            .padding(14.dp)
            .testTag("decision-confirm-panel"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Confirm irreversible choice", role = Type.Title4.strong, ink = Ink.Danger)
        Text(confirmation.label, role = Type.Body, ink = Ink.Strong, lines = 4)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onActivate = onCancel,
                appearance = Look.QuietButton,
                modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTargetDp.dp),
            ) {
                Text("Back", role = Type.Label.strong, ink = Ink.Text)
            }
            Button(
                onActivate = onConfirm,
                appearance = Look.DangerButton,
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = MinTouchTargetDp.dp)
                    .testTag("decision-confirm-button"),
            ) {
                Text("Confirm", role = Type.Label.strong, ink = Ink.OnAccent)
            }
        }
    }
}
