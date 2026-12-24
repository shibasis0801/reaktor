@file:OptIn(kotlin.time.ExperimentalTime::class)

package dev.shibasis.reaktor.ui.machinesignal.pane

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Line
import dev.shibasis.reaktor.surface.PanePreferences
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.ViewState
import dev.shibasis.reaktor.surface.compose.Button
import dev.shibasis.reaktor.surface.compose.Icon
import dev.shibasis.reaktor.surface.compose.LocalSurfaceEnvironment
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.Look
import dev.shibasis.reaktor.surface.compose.StateView
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.color
import dev.shibasis.reaktor.surface.compose.mobile.MinTouchTargetDp
import dev.shibasis.reaktor.surface.compose.mobile.ToneChip
import kotlin.time.Clock

@Composable
fun PaneFrame(
    spec: PaneFrameSpec,
    slots: PaneSlots = PaneSlots(),
    inspector: Pair<InspectorState, InspectorContent>? = null,
    modifier: Modifier = Modifier,
    body: @Composable () -> Unit,
) {
    val schema = LocalThemeSnapshot.current.schema
    val env = LocalSurfaceEnvironment.current
    Column(
        modifier
            .fillMaxSize()
            .background(schema.fill(Fill.Canvas).color)
            .testTag("pane:${spec.id}"),
    ) {
        PaneHeaderBar(spec = spec, slots = slots)
        slots.banner?.invoke()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val inspectorPair = inspector?.takeIf { it.first.open }
            val hidden = if (inspectorPair == null) setOf(PaneRegions.InspectorId) else emptySet()
            val plan = PaneRegions.planFor(
                width = maxWidth.value,
                height = maxHeight.value,
                metrics = spec.metrics,
                textScale = env.textScale,
                preferences = PanePreferences(hidden = hidden),
            )
            val inspectorLayout = resolveInspectorLayout(inspectorPair != null, plan)
            val inspectorWidth = (plan.sizes[PaneRegions.InspectorId] ?: spec.metrics.inspectorWidth).dp
            PaneBodyContainer(
                spec = spec,
                slots = slots,
                inspector = inspectorPair,
                inspectorLayout = inspectorLayout,
                inspectorWidth = inspectorWidth,
                body = body,
            )
        }
        slots.footer?.invoke()
    }
}

private fun resolveInspectorLayout(open: Boolean, plan: dev.shibasis.reaktor.surface.PanePlan): InspectorLayout = when {
    !open || PaneRegions.InspectorId in plan.collapsed -> InspectorLayout.Hidden
    PaneRegions.InspectorId in plan.overlays -> InspectorLayout.Overlay
    else -> InspectorLayout.Docked
}

@Composable
private fun PaneHeaderBar(spec: PaneFrameSpec, slots: PaneSlots) {
    val schema = LocalThemeSnapshot.current.schema
    Column(Modifier.fillMaxWidth().background(schema.fill(Fill.Surface).color)) {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(spec.title, role = Type.Title3.strong, ink = Ink.Strong, lines = 1)
                if (!spec.subtitle.isNullOrBlank()) {
                    Text(spec.subtitle, role = Type.Meta, ink = Ink.Muted, lines = 1)
                }
            }
            TruthChip(truth = spec.truth)
            slots.refresh?.let { refresh ->
                Button(
                    onActivate = refresh.onRefresh,
                    busy = refresh.busy,
                    appearance = Look.QuietButton,
                    modifier = Modifier.defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp),
                ) {
                    Icon(Glyphs.Refresh, label = refresh.label, modifier = Modifier.size(16.dp), ink = Ink.Muted)
                }
            }
            slots.headerActions?.invoke(this)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(schema.line(Line.Subtle).color))
    }
}

@Composable
private fun PaneBodyContainer(
    spec: PaneFrameSpec,
    slots: PaneSlots,
    inspector: Pair<InspectorState, InspectorContent>?,
    inspectorLayout: InspectorLayout,
    inspectorWidth: Dp,
    body: @Composable () -> Unit,
) {
    val viewState = spec.readState?.viewState(Clock.System.now(), spec.hasData)
        ?: if (spec.hasData) null else ViewState.Empty
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                PaneContentOrState(spec = spec, viewState = viewState, refresh = slots.refresh, body = body)
            }
            if (inspector != null && inspectorLayout == InspectorLayout.Docked) {
                PaneInspector(
                    state = inspector.first,
                    content = inspector.second,
                    layout = InspectorLayout.Docked,
                    modifier = Modifier.width(inspectorWidth).fillMaxHeight(),
                )
            }
        }
        if (inspector != null && inspectorLayout == InspectorLayout.Overlay) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                PaneInspector(
                    state = inspector.first,
                    content = inspector.second,
                    layout = InspectorLayout.Overlay,
                    modifier = Modifier.width(inspectorWidth).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun PaneContentOrState(
    spec: PaneFrameSpec,
    viewState: ViewState?,
    refresh: PaneRefresh?,
    body: @Composable () -> Unit,
) {
    when (viewState) {
        null -> body()

        ViewState.Stale -> Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                ToneChip(label = "Stale data", ink = Ink.Warn, leadingGlyph = Glyphs.Clock)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { body() }
        }

        ViewState.Loading, ViewState.Empty, ViewState.Failed, ViewState.Unavailable, ViewState.Gone -> {
            val detail = spec.readState?.error ?: spec.emptyDetail
            val heading = when (viewState) {
                ViewState.Loading -> "Loading…"
                ViewState.Failed -> "Could not load ${spec.title}"
                else -> spec.emptyTitle
            }
            StateView(
                state = viewState,
                modifier = Modifier.fillMaxSize().padding(24.dp),
                action = refresh?.let {
                    {
                        Button(onActivate = it.onRefresh, appearance = Look.PrimaryButton) {
                            Text(it.label, role = Type.Label.strong, ink = Ink.OnAccent)
                        }
                    }
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(heading, role = Type.Title3.strong, ink = Ink.Strong, lines = 2)
                    if (detail.isNotBlank()) {
                        Text(detail, role = Type.Body, ink = Ink.Muted, lines = 4)
                    }
                }
            }
        }
    }
}

@Composable
fun PaneInspector(
    state: InspectorState,
    content: InspectorContent,
    layout: InspectorLayout,
    modifier: Modifier = Modifier,
) {
    if (!state.open || layout == InspectorLayout.Hidden) return
    val schema = LocalThemeSnapshot.current.schema
    val background = if (layout == InspectorLayout.Overlay) {
        schema.fill(Fill.Overlay).color
    } else {
        schema.fill(Fill.Surface).color
    }
    Row(
        modifier
            .background(background)
            .then(
                if (layout == InspectorLayout.Overlay) {
                    Modifier.border(1.dp, schema.line(Line.Regular).color)
                } else {
                    Modifier
                },
            )
            .testTag("pane-inspector:${layout.name.lowercase()}"),
    ) {
        Box(Modifier.width(1.dp).fillMaxHeight().background(schema.line(Line.Subtle).color))
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(state.title, role = Type.Title4.strong, ink = Ink.Strong, lines = 1)
                    if (!state.subtitle.isNullOrBlank()) {
                        Text(state.subtitle, role = Type.Meta, ink = Ink.Muted, lines = 1)
                    }
                }
                content.headerTrailing?.invoke(this)
                Button(
                    onActivate = state.onClose,
                    appearance = Look.QuietButton,
                    modifier = Modifier.defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp),
                ) {
                    Icon(Glyphs.Close, label = "Close inspector", modifier = Modifier.size(16.dp), ink = Ink.Muted)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(schema.line(Line.Subtle).color))
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content.body,
            )
        }
    }
}
