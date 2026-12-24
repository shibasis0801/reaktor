package dev.shibasis.composeflow.compose.interaction

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import dev.shibasis.composeflow.runtime.ReactFlowState
import dev.shibasis.composeflow.runtime.ViewportTuning
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.rememberLease
import kotlin.math.exp
import kotlin.math.sqrt

data class FlowViewportGestureConfig(
    val minZoom: Double = ViewportTuning.minZoom,
    val maxZoom: Double = ViewportTuning.maxZoom,
    val wheelZoomSensitivity: Double = ViewportTuning.wheelZoomSensitivity,
    val wheelZoomFactorMin: Double = ViewportTuning.wheelZoomFactorMin,
    val wheelZoomFactorMax: Double = ViewportTuning.wheelZoomFactorMax,
    val controlZoomFactor: Double = ViewportTuning.controlZoomFactor,
)

fun interface FlowViewportPanStartGate {
    fun allows(position: Offset, buttons: PointerButtons): Boolean
}

fun Modifier.flowViewportGestures(
    state: ReactFlowState,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    platformBridge: FlowViewportPlatformBridge? = null,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = composed {
    FlowViewportPlatformGestureEffect(state, interactionState, config, platformBridge)
    this.flowWheelAndTrackpadViewportGestures(state, interactionState, config, platformBridge)
        .flowPointerViewportGestures(state, interactionState, config, onPaneClick, onPaneTap)
}

fun Modifier.flowViewportGestures(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    platformBridge: FlowViewportPlatformBridge? = null,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = composed {
    FlowViewportPlatformGestureEffect(controller, interactionState, config, platformBridge)
    this.flowWheelAndTrackpadViewportGestures(controller, interactionState, config, platformBridge)
        .flowPointerViewportGestures(controller, interactionState, config, onPaneClick, onPaneTap)
}

fun Modifier.flowViewportGestures(
    state: ReactFlowState,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    panStart: FlowViewportPanStartGate,
    platformBridge: FlowViewportPlatformBridge? = null,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = flowViewportGestures(
    ReactFlowViewportController(state), interactionState, config, panStart, platformBridge, onPaneClick, onPaneTap,
)

fun Modifier.flowViewportGestures(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    panStart: FlowViewportPanStartGate,
    platformBridge: FlowViewportPlatformBridge? = null,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = composed {
    FlowViewportPlatformGestureEffect(controller, interactionState, config, platformBridge)
    this.flowWheelAndTrackpadViewportGestures(controller, interactionState, config, platformBridge)
        .flowPointerViewportGestures(controller, interactionState, config, panStart, onPaneClick, onPaneTap)
}

// References:
// - Compose pointer input guidance: keep gesture recognizers small and composable so platform-
//   specific tuning can happen without rewriting the full scene renderer.
// - xyflow / React Flow viewport helpers: pan/zoom are editor-space transforms applied around a
//   chosen anchor. This file owns those gesture-to-transform mappings for Compose Desktop.
fun Modifier.flowWheelAndTrackpadViewportGestures(
    state: ReactFlowState,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    platformBridge: FlowViewportPlatformBridge? = null,
): Modifier = flowWheelAndTrackpadViewportGestures(
    ReactFlowViewportController(state), interactionState, config, platformBridge,
)

fun Modifier.flowWheelAndTrackpadViewportGestures(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    platformBridge: FlowViewportPlatformBridge? = null,
): Modifier = pointerInput(controller, interactionState, config, platformBridge) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: continue
            if (event.type != PointerEventType.Scroll || event.changes.any { it.isConsumed }) continue
            val scrollDelta = event.changes.fold(Offset.Zero) { delta, pointer -> delta + pointer.scrollDelta }
            if (scrollDelta == Offset.Zero) continue
            val isZoomGesture =
                event.keyboardModifiers.isCtrlPressed || event.keyboardModifiers.isMetaPressed
            interactionState.markViewportAsUserModified()
            if (isZoomGesture) {
                val anchor =
                    platformBridge?.resolveScrollAnchor(event, interactionState)
                        ?: change.position
                val factor =
                    exp(-(if (scrollDelta.y != 0f) scrollDelta.y else scrollDelta.x) * config.wheelZoomSensitivity)
                        .coerceIn(config.wheelZoomFactorMin, config.wheelZoomFactorMax)
                controller.zoomBy(factor, anchor, config)
            } else {
                val resolved = platformBridge?.resolveScrollPan(event, interactionState)
                    ?: (scrollDelta * (-ViewportTuning.wheelPanFactor * interactionState.canvasDensity).toFloat())
                val pan = if (event.keyboardModifiers.isShiftPressed && scrollDelta.x == 0f) Offset(resolved.y, 0f) else resolved
                controller.panBy(pan.x.toDouble(), pan.y.toDouble())
            }
            interactionState.updatePointerPosition(change.position)
            event.changes.forEach { it.consume() }
        }
    }
}

@Composable
fun FlowViewportPlatformGestureEffect(
    state: ReactFlowState,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    platformBridge: FlowViewportPlatformBridge?,
) {
    val epoch = LocalIslandEpoch.current
    key(platformBridge, state, interactionState, config) {
        rememberLease(epoch) {
            val subscription = platformBridge?.installViewportGestures(
                state = state,
                interactionState = interactionState,
                config = config,
            )
            AutoCloseable { subscription?.dispose() }
        }
    }
}

@Composable
fun FlowViewportPlatformGestureEffect(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    platformBridge: FlowViewportPlatformBridge?,
) {
    val epoch = LocalIslandEpoch.current
    key(platformBridge, controller, interactionState, config) {
        rememberLease(epoch) {
            val subscription = platformBridge?.installViewportGestures(
                controller = controller,
                interactionState = interactionState,
                config = config,
            )
            AutoCloseable { subscription?.dispose() }
        }
    }
}

fun Modifier.flowViewportPointerTracking(
    interactionState: FlowViewportInteractionState,
): Modifier = pointerInput(interactionState) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(pass = PointerEventPass.Initial)
            if (event.type == PointerEventType.Scroll) continue
            event.changes.firstOrNull()?.let { change ->
                interactionState.updatePointerPosition(change.position)
            }
        }
    }
}

fun Modifier.flowPointerViewportGestures(
    state: ReactFlowState,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = flowPointerViewportGestures(
    ReactFlowViewportController(state), interactionState, config, onPaneClick, onPaneTap,
)

fun Modifier.flowPointerViewportGestures(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = flowPointerViewportGesturesCore(controller, interactionState, config, null, onPaneClick, onPaneTap)

fun Modifier.flowPointerViewportGestures(
    state: ReactFlowState,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    panStart: FlowViewportPanStartGate,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = flowPointerViewportGestures(
    ReactFlowViewportController(state), interactionState, config, panStart, onPaneClick, onPaneTap,
)

fun Modifier.flowPointerViewportGestures(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    panStart: FlowViewportPanStartGate,
    onPaneClick: (() -> Unit)? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = flowPointerViewportGesturesCore(controller, interactionState, config, panStart, onPaneClick, onPaneTap)

private fun Modifier.flowPointerViewportGesturesCore(
    controller: FlowViewportController,
    interactionState: FlowViewportInteractionState,
    config: FlowViewportGestureConfig,
    panStart: FlowViewportPanStartGate?,
    onPaneClick: (() -> Unit)?,
    onPaneTap: ((Offset) -> Boolean)?,
): Modifier = pointerInput(controller, interactionState, config, panStart, onPaneClick, onPaneTap) {
    awaitEachGesture {
        var first = awaitPointerEvent(PointerEventPass.Initial)
        while (first.changes.none { it.pressed && !it.previousPressed }) first = awaitPointerEvent(PointerEventPass.Initial)
        val down = first.changes.first { it.pressed && !it.previousPressed }
        val downButtons = first.buttons
        var handButtonGesture = down.type == PointerType.Mouse &&
            (downButtons.isSecondaryPressed || downButtons.isTertiaryPressed)
        var panStartChecked = false
        var panStartAllowed = true
        var multiplePointerGesture = false
        val pointerSlop = flowViewportPointerSlop(viewConfiguration.touchSlop, down.type)
        interactionState.updatePointerPosition(down.position)
        var activePointerId = down.id
        var accumulatedDrag = Offset.Zero
        var dragStarted = false
        var viewportManipulated = false
        var secondaryButtonGesture = currentEvent.buttons.isSecondaryPressed
        var clickEligible = true
        var consumedDown = down.isConsumed
        awaitPointerEvent(PointerEventPass.Final)

        while (true) {
            val event = awaitPointerEvent()
            val pressedChanges = event.changes.filter(PointerInputChange::pressed)
            consumedDown = consumedDown || down.isConsumed
            val claimed = consumedDown || event.changes.any { it.isConsumed }
            secondaryButtonGesture = secondaryButtonGesture || event.buttons.isSecondaryPressed
            handButtonGesture = handButtonGesture || (down.type == PointerType.Mouse &&
                (secondaryButtonGesture || event.buttons.isTertiaryPressed))
            clickEligible = clickEligible && !secondaryButtonGesture && !claimed

            if (pressedChanges.isEmpty()) {
                if (!viewportManipulated && clickEligible) {
                    val point = event.changes.firstOrNull { it.id == activePointerId }?.position ?: down.position
                    if (onPaneTap?.invoke(point) != true) onPaneClick?.invoke()
                }
                break
            }

            if (claimed) continue

            if (pressedChanges.size > 1) {
                multiplePointerGesture = true
                clickEligible = false
                val centroid = pressedChanges.currentCentroid()
                val pan = pressedChanges.calculateGesturePan()
                val zoom = pressedChanges.calculateGestureZoom()
                if (pan != Offset.Zero || zoom != 1f) {
                    viewportManipulated = true
                    interactionState.markViewportAsUserModified()
                    if (pan != Offset.Zero) {
                        controller.panBy(pan.x.toDouble(), pan.y.toDouble())
                    }
                    if (zoom != 1f) {
                        controller.zoomBy(zoom.toDouble(), centroid, config)
                    }
                    pressedChanges.forEach { change ->
                        if (change.position != change.previousPosition) {
                            change.consume()
                        }
                    }
                }
                activePointerId = pressedChanges.first().id
                continue
            }

            val change = event.changes.firstOrNull { it.id == activePointerId }
                ?: pressedChanges.first().also { activePointerId = it.id }
            interactionState.updatePointerPosition(change.position)
            val delta = change.position - change.previousPosition
            if (!dragStarted) {
                accumulatedDrag += delta
                if (secondaryButtonGesture || accumulatedDrag.distance() > pointerSlop) {
                    dragStarted = true
                }
            }
            if (dragStarted && delta != Offset.Zero) {
                if (!multiplePointerGesture && !handButtonGesture) {
                    if (!panStartChecked) {
                        panStartAllowed = if (down.type == PointerType.Mouse && !downButtons.isPrimaryPressed) true
                            else panStart?.allows(down.position, downButtons) != false
                        panStartChecked = true
                    }
                    if (!panStartAllowed) {
                        clickEligible = false
                        continue
                    }
                }
                viewportManipulated = true
                interactionState.markViewportAsUserModified()
                controller.panBy(delta.x.toDouble(), delta.y.toDouble())
                change.consume()
            }
        }
    }
}

internal fun flowViewportPointerSlop(touchSlop: Float, pointerType: PointerType): Float =
    // Match Foundation's 0.125dp mouse / 18dp touch ratio; touch slop makes slow mouse pans stall.
    if (pointerType == PointerType.Mouse) touchSlop / 144f else touchSlop

fun ReactFlowState.zoomAroundCanvasCenter(
    factor: Double,
    minZoom: Double = ViewportTuning.minZoom,
    maxZoom: Double = ViewportTuning.maxZoom,
) {
    zoomBy(
        factor = factor,
        anchorX = canvasSize.width / 2.0,
        anchorY = canvasSize.height / 2.0,
        minZoom = minZoom,
        maxZoom = maxZoom,
    )
}

fun Modifier.requestPointerFocusOnFirstDown(
    onFirstDown: () -> Unit,
): Modifier = pointerInput(onFirstDown) {
    awaitEachGesture {
        awaitFirstDown(pass = PointerEventPass.Initial)
        onFirstDown()
    }
}

private fun List<PointerInputChange>.currentCentroid(): Offset = centroid(useCurrent = true)

private fun List<PointerInputChange>.previousCentroid(): Offset = centroid(useCurrent = false)

private fun List<PointerInputChange>.centroid(useCurrent: Boolean): Offset {
    if (isEmpty()) return Offset.Zero
    val sum = fold(Offset.Zero) { acc, change ->
        acc + if (useCurrent) change.position else change.previousPosition
    }
    return sum / size.toFloat()
}

private fun List<PointerInputChange>.calculateGesturePan(): Offset =
    currentCentroid() - previousCentroid()

private fun List<PointerInputChange>.calculateGestureZoom(): Float {
    if (size < 2) return 1f
    val currentCentroid = currentCentroid()
    val previousCentroid = previousCentroid()
    val currentRadius = averageRadius(currentCentroid, useCurrent = true)
    val previousRadius = averageRadius(previousCentroid, useCurrent = false)
    return if (currentRadius > 0f && previousRadius > 0f) {
        currentRadius / previousRadius
    } else {
        1f
    }
}

private fun List<PointerInputChange>.averageRadius(
    centroid: Offset,
    useCurrent: Boolean,
): Float =
    if (isEmpty()) {
        0f
    } else {
        sumOf { change ->
            val point = if (useCurrent) change.position else change.previousPosition
            (point - centroid).distance().toDouble()
        }.toFloat() / size.toFloat()
    }

private fun Offset.distance(): Float = sqrt(x * x + y * y)
