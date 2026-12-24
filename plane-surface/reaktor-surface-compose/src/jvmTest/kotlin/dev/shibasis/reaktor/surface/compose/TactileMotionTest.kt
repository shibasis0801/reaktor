package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.SurfaceMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TactileMotionTest {
    @Test
    fun surfaceMotionProvidesDistinctPressAndReleaseSprings() {
        val motion = SurfaceMotion.Default
        val pressTrace = motion.press.trace(32)
        val releaseTrace = motion.pressRelease.trace(32)
        assertTrue(pressTrace.millis > 0L)
        assertTrue(releaseTrace.millis > 0L)
        assertNotEquals(motion.press, motion.pressRelease)
    }

    @Test
    fun movingFaceDisplacesInDrawPhaseWithoutShiftingNeighborsAndHonorsReducedMotion() = runComposeUiTest {
        var pressed by mutableFloatStateOf(0f)
        var reduced by mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalReducedMotion provides reduced) {
                Column {
                    MovingFace(
                        travel = 2.dp,
                        press = { pressed },
                        scale = 0.96f,
                        tilt = 0.25f,
                        modifier = Modifier.size(120.dp, 48.dp).background(Color.DarkGray).testTag("face"),
                    ) {
                        Box(Modifier.size(120.dp, 48.dp))
                    }
                    Box(Modifier.size(120.dp, 24.dp).testTag("neighbor"))
                }
            }
        }
        val restingFace = onNodeWithTag("face").fetchSemanticsNode().boundsInRoot
        val restingNeighbor = onNodeWithTag("neighbor").fetchSemanticsNode().boundsInRoot

        pressed = 1f
        waitForIdle()
        val pressedFace = onNodeWithTag("face").fetchSemanticsNode().boundsInRoot
        assertNotEquals(restingFace, pressedFace)
        assertEquals(restingNeighbor, onNodeWithTag("neighbor").fetchSemanticsNode().boundsInRoot)

        reduced = true
        waitForIdle()
        assertEquals(restingFace, onNodeWithTag("face").fetchSemanticsNode().boundsInRoot)
        assertEquals(restingNeighbor, onNodeWithTag("neighbor").fetchSemanticsNode().boundsInRoot)
    }
}
