package dev.shibasis.reaktor.surface.compose

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Velocity
import dev.shibasis.reaktor.surface.Detent
import dev.shibasis.reaktor.surface.DisclosureInput
import dev.shibasis.reaktor.surface.DisclosureKernel
import dev.shibasis.reaktor.surface.FeedbackCue
import dev.shibasis.reaktor.surface.Release
import dev.shibasis.reaktor.surface.SettleEvent
import dev.shibasis.reaktor.surface.SettleKernel
import dev.shibasis.reaktor.surface.SettleProperties
import kotlinx.coroutines.launch

@Composable
fun Sheet(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    behavior: DisclosureBehavior = DisclosureKernel,
    content: @Composable SheetScope.() -> Unit,
) {
    val disclosure = rememberDisclosure(expanded, onExpandedChange, enabled, behavior)
    Box(modifier, propagateMinConstraints = true) { SheetScope(disclosure).content() }
}

@Stable
class SheetScope internal constructor(private val disclosure: Disclosure) {
    @Composable
    fun Trigger(
        modifier: Modifier = Modifier,
        appearance: ButtonAppearance = LocalAppearances.current.button,
        content: @Composable () -> Unit,
    ) = disclosure.Trigger(modifier, appearance, content)

    @Composable
    fun Content(
        appearance: PanelAppearance = LocalAppearances.current.sheet,
        scrim: Color = Color.Black.copy(alpha = 0.4f),
        detents: List<Detent> = listOf(Detent.Fit),
        footer: (@Composable () -> Unit)? = null,
        content: @Composable PanelScope.() -> Unit,
    ) {
        val dismiss = { disclosure.machine.send(DisclosureInput.Dismiss) }
        Presence(disclosure.properties.expanded) { exiting, exited ->
            Overlay(modal = !exiting) {
                OverlayBack(enabled = !exiting, onBack = dismiss)
                BottomSheetFrame(scrim, detents, footer, dismiss, exiting, exited) {
                    disclosure.Panel(appearance, disclosure::initialFocus) { PanelScope(disclosure).content() }
                }
            }
        }
    }
}

private fun detentRank(detent: Detent): Float = when (detent) {
    Detent.Fit -> 0.5f
    is Detent.Fraction -> detent.value
    Detent.Full -> 1f
}

@Composable
private fun BottomSheetFrame(
    scrim: Color,
    detents: List<Detent>,
    footer: (@Composable () -> Unit)?,
    onDismiss: () -> Unit,
    exiting: Boolean,
    exited: () -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val reducedMotion = LocalReducedMotion.current
    val overlayMotion = surfaceMotion.overlay
    val cue by rememberUpdatedState(LocalCuePlayer.current)
    val offset = remember { Animatable(Float.MAX_VALUE) }
    var extent by remember { mutableFloatStateOf(0f) }
    val orderedDetents = remember(detents) {
        detents.ifEmpty { listOf(Detent.Fit) }.sortedBy(::detentRank)
    }
    var activeIndex by remember(orderedDetents) { mutableStateOf(0) }
    val activeDetent = orderedDetents[activeIndex.coerceIn(0, orderedDetents.lastIndex)]
    val settleProps = remember { SettleProperties() }
    fun finishRelease(velocityY: Float) {
        if (orderedDetents.size > 1 && velocityY < -settleProps.flingVelocity && activeIndex < orderedDetents.lastIndex) {
            activeIndex += 1
            scope.launch { offset.animateTo(0f, overlayMotion.spec(reducedMotion)) }
            return
        }
        val event = SettleKernel.reduce(settleProps, Unit, Release(offset.value, extent, velocityY)).events.first()
        when (event) {
            SettleEvent.Dismiss -> {
                if (activeIndex > 0) {
                    activeIndex -= 1
                    scope.launch { offset.animateTo(0f, overlayMotion.spec(reducedMotion)) }
                } else {
                    cue(FeedbackCue.Selection)
                    onDismiss()
                }
            }
            SettleEvent.Restore, is SettleEvent.Snap -> scope.launch {
                offset.animateTo(0f, overlayMotion.spec(reducedMotion))
            }
        }
    }
    val closing by rememberUpdatedState(exiting)
    val settled by remember { derivedStateOf { !offset.isRunning && offset.value == 0f } }
    LaunchedEffect(extent > 0f) {
        if (extent > 0f && !closing) {
            if (reducedMotion) {
                offset.snapTo(0f)
            } else {
                offset.snapTo(extent)
                offset.animateTo(0f, overlayMotion.spec())
            }
        }
    }
    LaunchedEffect(exiting) {
        if (!exiting) {
            if (offset.value in 0f..extent && offset.value != 0f) {
                offset.animateTo(0f, overlayMotion.spec(reducedMotion))
            }
            return@LaunchedEffect
        }
        try {
            if (reducedMotion) {
                offset.snapTo(extent.coerceAtLeast(1f))
            } else {
                offset.animateTo(extent.coerceAtLeast(1f), overlayMotion.spec())
            }
        } finally {
            exited()
        }
    }
    val nestedConnection = remember(scope) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val dy = available.y
                if (dy < 0f && offset.value > 0f && source == NestedScrollSource.UserInput) {
                    val consumed = dy.coerceAtLeast(-offset.value)
                    scope.launch { offset.snapTo((offset.value + consumed).coerceAtLeast(0f)) }
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val dy = available.y
                if (dy > 0f && source == NestedScrollSource.UserInput) {
                    scope.launch { offset.snapTo((offset.value + dy).coerceAtLeast(0f)) }
                    return Offset(0f, dy)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (offset.value > 0f || available.y < -settleProps.flingVelocity) {
                    finishRelease(available.y)
                    return Velocity(0f, available.y)
                }
                return Velocity.Zero
            }
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .onEscape(onDismiss)
            .drawBehind {
                val visible = if (extent > 0f) (1f - (offset.value / extent).coerceIn(0f, 1f)) else 1f
                drawRect(scrim.copy(alpha = scrim.alpha * visible))
            }
            .then(
                if (exiting) Modifier.clearAndSetSemantics {}
                else Modifier.pointerInput(Unit) { detectTapGestures { onDismiss() } },
            ),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
            val detentModifier = when (activeDetent) {
                Detent.Fit -> Modifier.heightIn(max = maxHeight)
                Detent.Full -> Modifier.fillMaxHeight()
                is Detent.Fraction -> Modifier.heightIn(max = maxHeight * activeDetent.value)
            }
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .then(detentModifier)
                    .navigationBarsPadding()
                    .onSizeChanged { extent = it.height.toFloat() }
                    .graphicsLayer { translationY = offset.value.coerceAtMost(extent.coerceAtLeast(0f) + 1f) }
                    .then(if (settled) Modifier else Modifier.clearAndSetSemantics {})
                    .pointerInput(exiting) {
                        if (exiting) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                            }
                        } else {
                            detectTapGestures { }
                        }
                    }
                    .nestedScroll(nestedConnection)
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            scope.launch { offset.snapTo((offset.value + delta).coerceAtLeast(0f)) }
                        },
                        onDragStopped = { velocity -> finishRelease(velocity) },
                    ),
            ) {
                if (footer == null) {
                    content()
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxWidth().weight(1f, fill = false)) { content() }
                        Box(Modifier.fillMaxWidth()) { footer() }
                    }
                }
            }
        }
    }
}
