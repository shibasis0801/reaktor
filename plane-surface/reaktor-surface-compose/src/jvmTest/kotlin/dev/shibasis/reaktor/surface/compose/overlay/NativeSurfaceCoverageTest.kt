package dev.shibasis.reaktor.surface.compose.overlay

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.compose.LocalOverlayHost
import dev.shibasis.reaktor.surface.compose.Overlay
import dev.shibasis.reaktor.surface.compose.OverlayHost
import dev.shibasis.reaktor.surface.compose.Popover
import dev.shibasis.reaktor.surface.compose.SurfaceEnvironment
import dev.shibasis.reaktor.surface.compose.SurfaceEnvironmentProvider
import dev.shibasis.reaktor.surface.compose.coversNativeSurfaces
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A native view paints above every Compose pixel, so it asks the window's overlay host whether anything
 * in-window lies over it and steps aside while something does. These pin what counts as covering.
 */
@OptIn(ExperimentalTestApi::class)
class NativeSurfaceCoverageTest {
    private var host: OverlayHost? = null

    @Composable
    private fun Window(content: @Composable () -> Unit) = SurfaceEnvironmentProvider(SurfaceEnvironment()) {
        OverlayHost {
            val current = LocalOverlayHost.current
            SideEffect { host = current }
            Box(Modifier.requiredSize(600.dp, 400.dp)) { content() }
        }
    }

    private fun covers(region: Rect) = requireNotNull(host).covers(region)

    @Test
    fun anOpenPopoverCoversOnlyWhatItsPanelLiesOver() = runComposeUiTest {
        var open by mutableStateOf(false)
        setContent {
            Window {
                Popover(open, { open = it }) {
                    Trigger(Modifier.testTag("trigger")) { BasicText("Workspace") }
                    Content { Box(Modifier.requiredSize(160.dp, 90.dp).testTag("panel")) }
                }
            }
        }
        val root = onRoot().fetchSemanticsNode().boundsInWindow
        assertFalse(covers(root), "nothing is open, so nothing covers")
        open = true
        waitForIdle()
        val panel = onNodeWithTag("panel").fetchSemanticsNode().boundsInWindow
        val corner = Rect(root.right - 20f, root.bottom - 20f, root.right, root.bottom)
        assertFalse(panel.overlaps(corner))
        assertTrue(covers(panel), "a native view under the panel steps aside")
        assertFalse(covers(corner), "one beside the panel keeps showing")
        open = false
        waitForIdle()
        assertFalse(covers(panel), "closing the popover gives the native view back")
    }

    @Test
    fun aModalLayerCoversEverythingAndTransientChromeCoversNothing() = runComposeUiTest {
        var modal by mutableStateOf(false)
        var transient by mutableStateOf(false)
        setContent {
            Window {
                if (transient) Overlay(modal = false, occludes = false) { Box(Modifier.fillMaxSize().testTag("tip")) }
                if (modal) Overlay(modal = true) { Box(Modifier.requiredSize(40.dp).testTag("modal")) }
            }
        }
        val root = onRoot().fetchSemanticsNode().boundsInWindow
        val corner = Rect(root.right - 10f, root.bottom - 10f, root.right, root.bottom)
        transient = true
        waitForIdle()
        assertFalse(covers(root), "a tooltip or toast never asks a native view to vanish")
        modal = true
        waitForIdle()
        assertTrue(covers(corner), "a modal layer covers the whole window")
        modal = false
        waitForIdle()
        assertFalse(covers(corner))
    }

    @Test
    fun inWindowContentMarkedAsCoveringCoversWhileItIsComposed() = runComposeUiTest {
        var palette by mutableStateOf(false)
        setContent {
            Window {
                if (palette) Box(Modifier.offset(100.dp, 50.dp).requiredSize(200.dp, 120.dp).coversNativeSurfaces().testTag("palette"))
            }
        }
        val root = onRoot().fetchSemanticsNode().boundsInWindow
        assertFalse(covers(root))
        palette = true
        waitForIdle()
        val bounds = onNodeWithTag("palette").fetchSemanticsNode().boundsInWindow
        assertTrue(covers(bounds))
        assertFalse(covers(Rect(0f, 0f, 10f, 10f)), "only the palette's own area is covered")
        palette = false
        waitForIdle()
        assertFalse(covers(bounds))
    }
}
