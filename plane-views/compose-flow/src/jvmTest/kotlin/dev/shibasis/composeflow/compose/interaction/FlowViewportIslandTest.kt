package dev.shibasis.composeflow.compose.interaction

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.composeflow.runtime.ReactFlowState
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class FlowViewportIslandTest {
    @Test
    fun islandExposesIdentityAndEscapeThenTabLeavesCanvas() = runComposeUiTest {
        val spec = FlowViewportIslandSpec(id = "flow-main", label = "Canvas flow", focusable = false)
        setContent {
            Column {
                FlowViewportIsland(Modifier.size(320.dp, 200.dp).testTag("flow-island"), spec = spec) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .testTag("flow-engine")
                            .onKeyEvent { it.type == KeyEventType.KeyDown && it.key == Key.Tab }
                            .focusable(),
                    )
                }
                Box(Modifier.size(20.dp).testTag("after").focusable())
            }
        }
        val islandNode = onNodeWithTag("flow-island").fetchSemanticsNode()
        assertEquals("flow-main", islandNode.config.getOrNull(ReaktorElementIdKey))
        assertEquals(listOf("Canvas flow"), islandNode.config.getOrNull(SemanticsProperties.ContentDescription))

        onNodeWithTag("flow-engine").requestFocus()
        onNodeWithTag("flow-engine").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.Tab) }
        onNodeWithTag("flow-engine").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        onRoot().performKeyInput { pressKey(Key.Tab) }
        onNodeWithTag("after").assertIsFocused()
    }

    @Test
    fun epochChangeAndDisposalTearDownPlatformGestureLeasesDeterministically() = runComposeUiTest {
        var installs by mutableIntStateOf(0)
        var disposals by mutableIntStateOf(0)
        val bridge = object : FlowViewportPlatformBridge {
            override fun installViewportGestures(
                state: ReactFlowState,
                interactionState: FlowViewportInteractionState,
                config: FlowViewportGestureConfig,
            ): FlowViewportPlatformGestureSubscription {
                installs++
                return FlowViewportPlatformGestureSubscription { disposals++ }
            }
        }
        val flowState = ReactFlowState()
        val interaction = FlowViewportInteractionState()
        val config = FlowViewportGestureConfig()
        var epoch by mutableLongStateOf(1L)
        var mounted by mutableStateOf(true)

        setContent {
            if (mounted) {
                FlowViewportIsland(Modifier.size(200.dp), epoch = epoch) {
                    FlowViewportPlatformGestureEffect(flowState, interaction, config, bridge)
                }
            }
        }
        waitForIdle()
        assertEquals(1, installs)
        assertEquals(0, disposals)

        epoch = 2L
        waitForIdle()
        assertEquals(2, installs)
        assertEquals(1, disposals)

        mounted = false
        waitForIdle()
        assertEquals(2, installs)
        assertEquals(2, disposals)
    }
}
