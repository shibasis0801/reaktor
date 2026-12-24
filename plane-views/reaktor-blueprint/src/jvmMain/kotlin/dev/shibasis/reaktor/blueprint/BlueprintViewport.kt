package dev.shibasis.reaktor.blueprint

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.geometry.Offset
import dev.shibasis.composeflow.compose.interaction.FlowViewportController
import dev.shibasis.composeflow.compose.interaction.FlowViewportGestureConfig
import dev.shibasis.composeflow.compose.interaction.FlowViewportInteractionState
import dev.shibasis.composeflow.compose.interaction.FlowViewportPanStartGate
import dev.shibasis.composeflow.compose.interaction.FlowViewportPlatformBridge
import dev.shibasis.composeflow.compose.interaction.ProvideFlowViewportPlatformBridge
import dev.shibasis.composeflow.compose.interaction.flowViewportGestures
import dev.shibasis.composeflow.compose.interaction.rememberFlowDesktopViewportPlatformBridge
import dev.shibasis.composeflow.compose.interaction.rememberFlowViewportInteractionState

typealias BlueprintViewportController = FlowViewportController
typealias BlueprintViewportGestureConfig = FlowViewportGestureConfig
typealias BlueprintViewportInteractionState = FlowViewportInteractionState
typealias BlueprintViewportPanStartGate = FlowViewportPanStartGate

@Composable
fun rememberBlueprintViewportInteractionState(): BlueprintViewportInteractionState =
    rememberFlowViewportInteractionState()

fun Modifier.blueprintViewportGestures(
    controller: BlueprintViewportController,
    interaction: BlueprintViewportInteractionState,
    config: BlueprintViewportGestureConfig = BlueprintViewportGestureConfig(),
    panStart: BlueprintViewportPanStartGate = BlueprintViewportPanStartGate { _, _ -> true },
    platformBridge: FlowViewportPlatformBridge? = null,
    onPaneTap: ((Offset) -> Boolean)? = null,
): Modifier = flowViewportGestures(
    controller = controller,
    interactionState = interaction,
    config = config,
    panStart = panStart,
    platformBridge = platformBridge,
    onPaneTap = onPaneTap,
)

@Composable
fun rememberBlueprintViewportBridge(window: ComposeWindow?): FlowViewportPlatformBridge? =
    rememberFlowDesktopViewportPlatformBridge(window)

@Composable
fun ProvideBlueprintViewport(
    bridge: FlowViewportPlatformBridge?,
    content: @Composable () -> Unit,
) = ProvideFlowViewportPlatformBridge(bridge, content)
