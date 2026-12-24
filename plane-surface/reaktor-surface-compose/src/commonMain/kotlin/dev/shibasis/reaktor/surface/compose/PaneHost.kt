package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.clearCompositionErrors
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Axis
import dev.shibasis.reaktor.surface.KeyName
import dev.shibasis.reaktor.surface.KeyStroke
import dev.shibasis.reaktor.surface.PanePreferences
import dev.shibasis.reaktor.surface.PaneSpec
import dev.shibasis.reaktor.surface.Region
import dev.shibasis.reaktor.surface.RegionEdge
import dev.shibasis.reaktor.surface.SplitterBehavior
import dev.shibasis.reaktor.surface.SplitterKernel
import dev.shibasis.reaktor.surface.SplitterProperties
import dev.shibasis.reaktor.surface.plan
import kotlin.coroutines.cancellation.CancellationException

@Stable
class PaneScope internal constructor(val width: Dp, val height: Dp, val collapsed: Set<String>)

/** An isolated pane failure captured by [PaneHost] or [PaneErrorBoundary], with a callback to remount cleanly. */
@Stable
data class PaneError(
    val region: Region?,
    val cause: Throwable,
    val reload: () -> Unit,
)

/** Shell-level fallback renderer for isolated pane failures inside [PaneHost]. */
@Stable
interface PaneErrorFallback {
    @Composable
    fun Content(scope: PaneScope, error: PaneError)
}

/** Optional shell-level fallback rendered when a pane throws inside [PaneHost]. */
val LocalPaneErrorFallback = staticCompositionLocalOf<PaneErrorFallback?> { null }

/** Optional shell-level observer notified whenever [PaneHost] or [PaneErrorBoundary] isolates a pane exception. */
val LocalPaneErrorHandler = compositionLocalOf<((Region?, Throwable) -> Unit)?> { null }

/**
 * Isolates synchronous composition and layout exceptions inside a [SubcomposeLayout] boundary so a failing
 * subtree renders [fallback] instead of aborting the enclosing composition or freezing sibling panes.
 */
@Composable
fun PaneErrorBoundary(
    modifier: Modifier = Modifier,
    resetKey: Any? = null,
    region: Region? = null,
    onError: ((Throwable) -> Unit)? = null,
    fallback: @Composable (error: Throwable, reload: () -> Unit) -> Unit = { error, reload ->
        DefaultPaneFallback(error, reload)
    },
    content: @Composable () -> Unit,
) {
    val hostErrorHandler = LocalPaneErrorHandler.current
    var generation by remember(resetKey) { mutableIntStateOf(0) }
    var caught by remember(resetKey) { mutableStateOf<Throwable?>(null) }
    val latestOnError by rememberUpdatedState(onError)
    val latestHostHandler by rememberUpdatedState(hostErrorHandler)
    val reload: () -> Unit = {
        caught = null
        generation++
    }
    key(resetKey) {
        SubcomposeLayout(modifier) { constraints ->
            val activeError = caught
            val slotGeneration = generation
            val placeables = if (activeError != null) {
                subcomposeFallback("boundary-fallback-$resetKey-$slotGeneration", constraints) {
                    fallback(activeError, reload)
                }
            } else {
                try {
                    subcompose("boundary-content-$resetKey-$slotGeneration") {
                        Box(propagateMinConstraints = true) { content() }
                    }.map { it.measure(constraints) }
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    clearCompositionErrors()
                    if (caught !== error) {
                        caught = error
                        latestOnError?.invoke(error)
                        latestHostHandler?.invoke(region, error)
                    }
                    subcomposeFallback("boundary-fallback-$resetKey-$slotGeneration", constraints) {
                        fallback(error, reload)
                    }
                }
            }
            val width = (placeables.maxOfOrNull { it.width } ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
            val height = (placeables.maxOfOrNull { it.height } ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(width, height) {
                placeables.forEach { it.placeRelative(0, 0) }
            }
        }
    }
}

private fun androidx.compose.ui.layout.SubcomposeMeasureScope.subcomposeFallback(
    slotId: Any,
    constraints: Constraints,
    content: @Composable () -> Unit,
): List<androidx.compose.ui.layout.Placeable> = try {
    subcompose(slotId) {
        Box(propagateMinConstraints = true) { content() }
    }.map { it.measure(constraints) }
} catch (fallbackError: Throwable) {
    if (fallbackError is CancellationException) throw fallbackError
    clearCompositionErrors()
    subcompose("$slotId-safe") {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            BasicText("This pane encountered an error.")
        }
    }.map { it.measure(constraints) }
}

@Composable
private fun DefaultPaneFallback(error: Throwable, reload: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(16.dp).testTag("pane-error-boundary"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("This pane encountered an error", lines = 2)
            Text(error.message?.takeIf(String::isNotBlank) ?: error::class.simpleName.orEmpty(), lines = 4)
            Button(onActivate = reload, modifier = Modifier.testTag("pane-error-reload")) {
                Text("Reload pane")
            }
        }
    }
}

@Composable
fun PaneHost(
    spec: PaneSpec,
    preferences: PanePreferences,
    onPreferencesChange: (PanePreferences) -> Unit,
    modifier: Modifier = Modifier,
    behavior: SplitterBehavior = SplitterKernel(),
    appearance: SplitterAppearance = LocalAppearances.current[Appearance.Splitter],
    focus: PaneHostFocus = remember { PaneHostFocus() },
    splitterModifier: (Region) -> Modifier = { Modifier },
    onPaneError: ((Region?, Throwable) -> Unit)? = null,
    paneFallback: PaneErrorFallback? = null,
    main: @Composable PaneScope.() -> Unit,
    region: @Composable PaneScope.(Region) -> Unit,
) {
    val latest by rememberUpdatedState(preferences)
    val changed by rememberUpdatedState(onPreferencesChange)
    val parent = LocalPaneFocusGroup.current
    val coordinator = parent?.owner ?: focus
    val host = remember(coordinator, parent) { PaneFocusHost(parent) }
    DisposableEffect(coordinator, host) {
        coordinator.add(host)
        onDispose { coordinator.remove(host) }
    }
    val scale = LocalDensity.current.fontScale
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(modifier.onPlaced { host.coordinates = it }.onPreviewKeyEvent { event ->
        val stroke = event.stroke()
        event.type == KeyEventType.KeyDown && stroke != null && stroke.key == KeyName.F6 && !stroke.meta && !stroke.control && !stroke.alt && coordinator.cycle(stroke.shift)
    }) {
        val plan = spec.plan(maxWidth.value, maxHeight.value, scale, preferences)
        val shown = spec.regions.filter { it.id in plan.sizes }
        val starts = shown.filter { it.edge == RegionEdge.Start }
        val ends = shown.filter { it.edge == RegionEdge.End }
        val bottoms = shown.filter { it.edge == RegionEdge.Bottom }
        val roomAcross = plan.mainWidth - spec.mainMinWidth * scale
        val roomDown = plan.mainHeight - spec.mainMinHeight * scale
        val order = (starts + listOf(null) + bottoms + ends).map { it?.id }
        SideEffect {
            host.order = order
            host.rightToLeft = rightToLeft
        }
        val handle = @Composable { item: Region ->
            if (item.min < item.max) {
                val size = plan.sizes.getValue(item.id)
                val bottom = item.edge == RegionEdge.Bottom
                SplitterHandle(
                    SplitterProperties(
                        size = size,
                        min = item.min * scale,
                        max = minOf(item.max, if (item.id in plan.overlays) maxWidth.value else size + if (bottom) roomDown else roomAcross),
                        initial = item.preferred,
                        collapsible = item.collapsible,
                        reversed = item.edge != RegionEdge.Start,
                        axis = if (bottom) Axis.Vertical else Axis.Horizontal,
                        rightToLeft = rightToLeft,
                    ),
                    if (bottom) SplitAxis.Vertical else SplitAxis.Horizontal,
                    behavior,
                    appearance,
                    "$SplitterPart/${item.id}",
                    item.label?.let { label -> splitterModifier(item).semantics { contentDescription = label } } ?: splitterModifier(item),
                ) { change ->
                    changed(if (change.collapsed) latest.copy(hidden = latest.hidden + item.id)
                        else latest.copy(sizes = latest.sizes + (item.id to change.size), hidden = latest.hidden - item.id))
                }
            }
        }
        val hostFallback = LocalPaneErrorFallback.current
        val hostErrorHandler = LocalPaneErrorHandler.current
        val latestOnPaneError by rememberUpdatedState(onPaneError)
        val latestHostErrorHandler by rememberUpdatedState(hostErrorHandler)
        val latestFallback by rememberUpdatedState(paneFallback ?: hostFallback)
        val pane = @Composable { item: Region?, content: @Composable PaneScope.() -> Unit ->
            val group = remember(host) { PaneFocusGroup(coordinator) }
            DisposableEffect(host, group) {
                host.groups[item?.id] = group
                onDispose { if (host.groups[item?.id] === group) host.groups.remove(item?.id) }
            }
            val slotKey = item?.id ?: "main"
            var generation by remember(slotKey) { mutableIntStateOf(0) }
            var caught by remember(slotKey) { mutableStateOf<Throwable?>(null) }
            val reload: () -> Unit = {
                caught = null
                generation++
            }
            CompositionLocalProvider(LocalPaneFocusGroup provides group) {
                SubcomposeLayout(group.modifier()) { constraints ->
                    val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.toDp() else Dp.Infinity
                    val maxHeight = if (constraints.hasBoundedHeight) constraints.maxHeight.toDp() else Dp.Infinity
                    val scope = PaneScope(maxWidth, maxHeight, plan.collapsed)
                    val activeError = caught
                    val placeables = if (activeError != null) {
                        val paneError = PaneError(item, activeError, reload)
                        subcomposeFallback("pane-fallback-$slotKey-$generation", constraints) {
                            val custom = latestFallback
                            if (custom != null) custom.Content(scope, paneError) else DefaultPaneFallback(activeError, reload)
                        }
                    } else {
                        try {
                            subcompose("pane-content-$slotKey-$generation") {
                                Box(propagateMinConstraints = true) { scope.content() }
                            }.map { it.measure(constraints) }
                        } catch (error: Throwable) {
                            if (error is CancellationException) throw error
                            clearCompositionErrors()
                            if (caught !== error) {
                                caught = error
                                latestOnPaneError?.invoke(item, error)
                                latestHostErrorHandler?.invoke(item, error)
                            }
                            val paneError = PaneError(item, error, reload)
                            subcomposeFallback("pane-fallback-$slotKey-$generation", constraints) {
                                val custom = latestFallback
                                if (custom != null) custom.Content(scope, paneError) else DefaultPaneFallback(error, reload)
                            }
                        }
                    }
                    val width = (placeables.maxOfOrNull { it.width } ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
                    val height = (placeables.maxOfOrNull { it.height } ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
                    layout(width, height) {
                        placeables.forEach { it.placeRelative(0, 0) }
                    }
                }
            }
        }
        Layout(content = {
            Row(Modifier.fillMaxSize()) {
                starts.forEach { item ->
                    key(item.id) {
                        Box(Modifier.width(plan.sizes.getValue(item.id).dp).fillMaxHeight(), propagateMinConstraints = true) {
                            pane(item) { region(item) }
                        }
                        handle(item)
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), propagateMinConstraints = true) { pane(null, main) }
                    bottoms.forEach { item ->
                        key(item.id) {
                            handle(item)
                            Box(Modifier.height(plan.sizes.getValue(item.id).dp).fillMaxWidth(), propagateMinConstraints = true) {
                                pane(item) { region(item) }
                            }
                        }
                    }
                }
            }
            ends.forEach { item ->
                key(item.id) {
                    Row(Modifier.fillMaxHeight()) {
                        handle(item)
                        Box(Modifier.width(plan.sizes.getValue(item.id).dp).fillMaxHeight(), propagateMinConstraints = true) {
                            pane(item) { region(item) }
                        }
                    }
                }
            }
        }, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
            val endSlots = measurables.drop(1).map { it.measure(Constraints(
                maxWidth = constraints.maxWidth,
                minHeight = constraints.maxHeight,
                maxHeight = constraints.maxHeight,
            )) }
            val docked = ends.zip(endSlots).filter { (item, _) -> item.id !in plan.overlays }.sumOf { (_, slot) -> slot.width }
            val mainWidth = (constraints.maxWidth - docked).coerceAtLeast(0)
            val body = measurables.first().measure(constraints.copy(minWidth = mainWidth, maxWidth = mainWidth))
            layout(constraints.maxWidth, constraints.maxHeight) {
                body.placeRelative(0, 0)
                var end = constraints.maxWidth - endSlots.sumOf { it.width }
                endSlots.forEach { slot ->
                    slot.placeRelative(end, 0)
                    end += slot.width
                }
            }
        }
    }
}

private val LocalPaneFocusGroup = staticCompositionLocalOf<PaneFocusGroup?> { null }

@Composable
fun Modifier.paneFocus(focus: PaneHostFocus): Modifier {
    val parent = LocalPaneFocusGroup.current
    val coordinator = parent?.owner ?: focus
    val host = remember(coordinator, parent) { PaneFocusHost(parent) }
    val group = remember(host) { PaneFocusGroup(coordinator) }
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
    DisposableEffect(coordinator, host, group) {
        host.groups[null] = group
        host.order = listOf(null)
        coordinator.add(host)
        onDispose { coordinator.remove(host) }
    }
    SideEffect { host.rightToLeft = rightToLeft }
    return this.then(group.modifier()).onPlaced { host.coordinates = it }.onPreviewKeyEvent { event ->
        val stroke = event.stroke()
        event.type == KeyEventType.KeyDown && stroke != null && stroke.key == KeyName.F6 && !stroke.meta && !stroke.control && !stroke.alt && coordinator.cycle(stroke.shift)
    }
}

internal class PaneFocusGroup(val owner: PaneHostFocus) {
    private val requester = FocusRequester()
    private var focused = false

    fun modifier(): Modifier = Modifier.focusRequester(requester)
        .onFocusChanged { focused = it.hasFocus }
        .focusProperties { onExit = { requester.saveFocusedChild() } }.focusGroup()

    fun hasFocus(): Boolean = focused
    fun request(): Boolean = requester.restoreFocusedChild() || requester.requestFocus()
}

internal class PaneFocusHost(val parent: PaneFocusGroup?) {
    val groups = mutableMapOf<String?, PaneFocusGroup>()
    var order: List<String?> = emptyList()
    var rightToLeft = false
    var coordinates: LayoutCoordinates? = null

    fun entries(): List<PaneFocusGroup> = order.mapNotNull(groups::get)
    fun bounds(): Rect? = coordinates?.takeIf { it.isAttached }?.boundsInWindow()
}

@Stable
class PaneHostFocus {
    private val hosts = mutableListOf<PaneFocusHost>()

    internal fun add(host: PaneFocusHost) {
        hosts += host
    }

    internal fun remove(host: PaneFocusHost) {
        hosts -= host
    }

    fun cycle(backward: Boolean = false): Boolean {
        val groups = leaves(null)
        if (groups.isEmpty()) return false
        val step = if (backward) -1 else 1
        val focused = groups.indexOfFirst { it.hasFocus() }
        val start = if (focused < 0) (if (step > 0) -1 else 0) else focused
        for (offset in 1..groups.size) {
            if (groups[(start + step * offset).mod(groups.size)].request()) return true
        }
        return true
    }

    private fun leaves(parent: PaneFocusGroup?): List<PaneFocusGroup> {
        val siblings = hosts.filter { it.parent === parent }
        val placed = siblings.mapNotNull { host -> host.bounds()?.let { host to it } }
        val ordered = readingOrder(placed, siblings.any { it.rightToLeft }) + siblings.filter { it.bounds() == null }
        return ordered.flatMap { it.entries() }.flatMap { group -> leaves(group).ifEmpty { listOf(group) } }
    }
}
