package dev.shibasis.reaktor.graph.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.node.ContainerNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.RouteNode
import dev.shibasis.reaktor.graph.navigation.BackStackEntry
import dev.shibasis.reaktor.graph.navigation.Pop
import kotlin.uuid.Uuid

val LocalGraph = staticCompositionLocalOf<Graph> {
    error("No Graph Provided")
}

val LocalBackStackEntry = staticCompositionLocalOf<BackStackEntry<*, *>?> { null }
val LocalGraphPreview = staticCompositionLocalOf { false }
val LocalGraphReducedMotion = staticCompositionLocalOf { false }

@Composable
fun GraphContent(
    graph: Graph,
    isFocused: Boolean = true
) {
    val entries by graph.backStack.entries.collectAsState()
    val topEntry = entries.lastOrNull()
    val saved = rememberSaveableStateHolder()
    val provided = remember(graph) { mutableSetOf<Uuid>() }
    val preview = LocalGraphPreview.current
    val reducedMotion = preview || LocalGraphReducedMotion.current
    val transition = remember(graph) { StackTransitionState(topEntry, entries.map { it.id }) }
    val observer = LocalGraphContentObserver.current

    BackHandlerContainer(
        modifier = Modifier.fillMaxSize(),
        intercept = entries.size > 1 && isFocused,
        onBack = { observer?.onBack(graph) { graph.dispatch(Pop) } ?: graph.dispatch(Pop) }
    ) { backProgress ->
        val revealing by remember(backProgress) { derivedStateOf { backProgress() > 0f } }
        val active = transition.update(entries, topEntry, revealing, animate = !reducedMotion)
            ?.takeIf { it.departing.edge.end.attachedNode() != null }
        DriveStackTransition(transition, active, reducedMotion)
        if (!preview) SideEffect { pruneSavedState(entries, active, provided, saved) }

        val visible = visibleEntries(entries, topEntry, revealing, active)
        val progress = { if (active == null || transition.startedId != active.id) 0f else transition.progress.value }
        visible.forEach { entry ->
            key(entry.id) {
                val top = entry === topEntry
                val exiting = active != null && entry === active.departing
                val layerModifier = when {
                    revealing -> Modifier.swipedBack(top, backProgress)
                    active != null -> Modifier.stackTransition(active.direction, entering = top, progress = progress)
                    else -> Modifier
                }
                val interaction = if (exiting) {
                    Modifier
                        .clearAndSetSemantics {}
                        .consumeAllPointers()
                        .focusProperties { canFocus = false }
                        .onPreviewKeyEvent { true }
                } else {
                    Modifier
                }
                Box(Modifier.fillMaxSize().then(layerModifier).then(interaction)) {
                    EntryContent(graph, entry, isFocused && top, saved, provided)
                }
            }
        }
    }
}

@Composable
private fun DriveStackTransition(
    transition: StackTransitionState,
    active: ActiveTransition?,
    reducedMotion: Boolean,
) {
    LaunchedEffect(active?.id, reducedMotion) {
        val current = active ?: return@LaunchedEffect
        if (reducedMotion) {
            transition.progress.snapTo(1f)
            if (transition.nextId == current.id) transition.clearedId = current.id
            return@LaunchedEffect
        }
        transition.progress.snapTo(0f)
        transition.startedId = current.id
        try {
            transition.progress.animateTo(1f, tween(TransitionMillis, easing = FastOutSlowInEasing))
        } finally {
            if (transition.nextId == current.id) transition.clearedId = current.id
        }
    }
}

private fun pruneSavedState(
    entries: List<BackStackEntry<*, *>>,
    active: ActiveTransition?,
    provided: MutableSet<Uuid>,
    saved: SaveableStateHolder,
) {
    val live = buildSet {
        entries.forEach { add(it.id) }
        active?.departing?.let { add(it.id) }
    }
    provided.filterNot { it in live }.forEach { saved.removeState(it.toString()) }
    provided.retainAll(live)
}

@Composable
private fun EntryContent(
    graph: Graph,
    entry: BackStackEntry<*, *>,
    isFocused: Boolean,
    saved: SaveableStateHolder,
    provided: MutableSet<Uuid>,
) {
    val node = entry.edge.end.attachedNode()
    if (node == null) {
        Logger.w("GraphContent: No attached node for route '${entry.edge.end.id}'. Screen will be blank.")
        return
    }
    if (!LocalGraphPreview.current) provided += entry.id
    if (node is Node && node.kind != NodeKind.Container && !LocalGraphPreview.current && graph.presentsScreens) {
        val route = (entry.edge.end as? RouteNode<*, *>)?.pattern?.original ?: "/"
        LaunchedEffect(entry.id, isFocused) {
            if (isFocused) {
                withFrameNanos { }
                graph.presentScreen(node, route, entry.id)
            }
        }
    }
    saved.Kept(entry.id) {
        CompositionLocalProvider(LocalBackStackEntry provides entry) {
            val observer = LocalGraphContentObserver.current
            val content: @Composable () -> Unit = {
                when (node) {
                    is ComposeContainer -> ContainerContent(node, isFocused)
                    is ComposeContent -> node.Content()
                }
            }
            if (observer == null || node !is Node) content() else observer.Content(node, isFocused, content)
        }
    }
}

private fun Modifier.swipedBack(top: Boolean, backProgress: () -> Float): Modifier =
    graphicsLayer {
        val progress = backProgress()
        translationX = if (top) size.width * progress else -size.width * UnderlayShift * (1f - progress)
    }.drawWithContent {
        drawContent()
        if (!top) drawRect(Color.Black, alpha = UnderlayDim * (1f - backProgress()))
    }

private enum class TransitionDirection { Push, Pop, Replace }

private class ActiveTransition(
    val departing: BackStackEntry<*, *>,
    val direction: TransitionDirection,
    val id: Int,
)

private class StackTransitionState(
    var current: BackStackEntry<*, *>?,
    var ids: List<Uuid>,
) {
    var transition: ActiveTransition? = null
    var swiping: Boolean = false
    var nextId: Int = 0
    var startedId by mutableIntStateOf(0)
    var clearedId by mutableIntStateOf(0)
    val progress = Animatable(1f)

    fun update(
        entries: List<BackStackEntry<*, *>>,
        top: BackStackEntry<*, *>?,
        revealing: Boolean,
        animate: Boolean,
    ): ActiveTransition? {
        if (revealing) {
            swiping = true
            transition = null
            current = top
            ids = entries.map { it.id }
            return null
        }
        val wasSwiping = swiping
        swiping = false
        val previous = current
        if (top?.id != previous?.id) {
            transition = nextTransition(entries, top, previous, animate && !wasSwiping)
            current = top
            ids = entries.map { it.id }
        }
        val active = transition
        return if (active != null && active.id != clearedId) active else null
    }

    private fun nextTransition(
        entries: List<BackStackEntry<*, *>>,
        top: BackStackEntry<*, *>?,
        previous: BackStackEntry<*, *>?,
        allowAnimate: Boolean,
    ): ActiveTransition? {
        if (!allowAnimate || previous == null || top == null) return null
        val direction = when {
            entries.any { it.id == previous.id } -> TransitionDirection.Push
            top.id in ids -> TransitionDirection.Pop
            else -> TransitionDirection.Replace
        }
        return ActiveTransition(previous, direction, ++nextId)
    }
}

private fun visibleEntries(
    entries: List<BackStackEntry<*, *>>,
    topEntry: BackStackEntry<*, *>?,
    revealing: Boolean,
    active: ActiveTransition?,
): List<BackStackEntry<*, *>> = when {
    revealing -> listOfNotNull(entries.getOrNull(entries.lastIndex - 1), topEntry)
    active == null -> listOfNotNull(topEntry)
    active.direction == TransitionDirection.Pop -> listOfNotNull(topEntry, active.departing)
    else -> listOfNotNull(active.departing, topEntry)
}

private fun Modifier.stackTransition(
    direction: TransitionDirection,
    entering: Boolean,
    progress: () -> Float,
): Modifier = graphicsLayer {
    val t = progress().coerceIn(0f, 1f)
    when (direction) {
        TransitionDirection.Push -> if (entering) {
            translationX = size.width * (1f - t)
            alpha = EnteringMinAlpha + (1f - EnteringMinAlpha) * t
        } else {
            val scale = 1f - (1f - DepthScale) * t
            translationX = -size.width * UnderlayShift * t
            scaleX = scale
            scaleY = scale
        }
        TransitionDirection.Pop -> if (entering) {
            val scale = DepthScale + (1f - DepthScale) * t
            translationX = -size.width * UnderlayShift * (1f - t)
            scaleX = scale
            scaleY = scale
            alpha = ReturnMinAlpha + (1f - ReturnMinAlpha) * t
        } else {
            translationX = size.width * t
            alpha = 1f - PopExitFade * t
        }
        TransitionDirection.Replace -> if (entering) {
            val scale = DepthScale + (1f - DepthScale) * t
            scaleX = scale
            scaleY = scale
            alpha = t
        } else {
            val scale = 1f - (1f - DepthScale) * t
            scaleX = scale
            scaleY = scale
            alpha = 1f - t
        }
    }
}.drawWithContent {
    drawContent()
    val t = progress().coerceIn(0f, 1f)
    val dim = when {
        direction == TransitionDirection.Push && !entering -> UnderlayDim * t
        direction == TransitionDirection.Pop && entering -> UnderlayDim * (1f - t)
        else -> 0f
    }
    if (dim > 0f) drawRect(Color.Black, alpha = dim)
}

private fun Modifier.consumeAllPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }
}

private const val UnderlayShift = .3f
private const val UnderlayDim = .12f
private const val DepthScale = .97f
private const val EnteringMinAlpha = .25f
private const val ReturnMinAlpha = .85f
private const val PopExitFade = .15f
private const val TransitionMillis = 220

@Composable
fun ContainerContent(node: ComposeContainer, isFocused: Boolean) {
    val sections = rememberSaveableStateHolder()
    val rendered = remember(node) { mutableSetOf<Uuid>() }

    val preview = LocalGraphPreview.current
    node.Content { childGraph, childFocused ->
        if (!preview) rendered += childGraph.id
        sections.Kept(childGraph.id) {
            GraphContent(childGraph, childFocused && isFocused)
        }
    }

    val children = (node as? ContainerNode)?.graphs ?: return
    if (!preview) SideEffect {
        val alive = children.mapTo(HashSet()) { it.id }
        rendered.filterNot { it in alive }.forEach { sections.removeState(it.toString()) }
        rendered.retainAll(alive)
    }
}

@Composable
private fun SaveableStateHolder.Kept(key: Uuid, content: @Composable () -> Unit) {
    if (LocalGraphPreview.current) content() else SaveableStateProvider(key.toString(), content)
}
