package dev.shibasis.reaktor.web.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.web.FrozenFrame
import dev.shibasis.reaktor.web.WebContent
import dev.shibasis.reaktor.web.WebSessionState
import dev.shibasis.reaktor.web.WebViewSurface
import dev.shibasis.reaktor.web.WebViewportConfig
import java.awt.EventQueue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class WebViewSurfaceTest {
    @Test
    fun panKeepsTheWholePageAndClipsOnlyTheWindowIntersection() {
        val host = Rect(-400f, -200f, 2480f, 1600f)
        val window = Rect(0f, 0f, 1800f, 1200f)
        val viewport = WebViewportConfig(DpSize(1440.dp, 900.dp), 1f, Rect(80f, 140f, 1600f, 1300f))
        val result = viewport.boundsIn(host, window, 2f)
        assertContentEquals(
            doubleArrayOf(-200.0, -100.0, 1440.0, 900.0, 40.0, 70.0, 760.0, 530.0),
            result.nativeCoordinates(),
        )
        assertEquals(Rect(480f, 340f, 2000f, 1400f), result.localClip)
        assertTrue(viewport.boundsIn(host, Rect.Zero, 2f).clip.isEmpty)
        assertEquals(0.0, WebViewportConfig().boundsIn(host, window, 2f).zoom)
    }

    @Test
    fun windowZoomKeepsTheNativeViewAlignedWithTheComposeFrameAndPreservesCssSize() {
        val viewport = WebViewportConfig(DpSize(1440.dp, 900.dp), 0.75f)
        val frame = Rect(1800f, 420f, 4230f, 1938.75f)
        val visible = Rect(1810f, 420f, 4130f, 1910f)
        val layout = viewport.boundsIn(frame, visible, 2.25f)
        val native = layout.onDisplay(2f)
        assertContentEquals(
            doubleArrayOf(900.0, 210.0, 1215.0, 759.375, 905.0, 210.0, 1160.0, 745.0),
            native.nativeCoordinates(),
        )
        assertEquals(1440.0, native.nativeCoordinates()[2] / native.zoom)
        assertEquals(900.0, native.nativeCoordinates()[3] / native.zoom)
        assertEquals(layout.localClip, native.localClip)
        assertEquals(0.0, WebViewportConfig().boundsIn(frame, visible, 2.25f).onDisplay(2f).zoom)
    }

    @Test
    fun displayConversionPreservesTheClipAndClampsOnlyExplicitZoom() {
        val host = Rect(13.5f, 15.75f, 913.5f, 615.75f)
        val clip = Rect(27f, 32f, 300f, 400f)
        val viewport = WebViewportConfig(DpSize(600.dp, 400.dp), clipBoundsInWindow = clip)
        val layout = viewport.boundsIn(host, host, 1.5f)
        assertSame(layout, layout.onDisplay(1.5f))
        val adjusted = layout.onDisplay(1.25f)
        assertSame(adjusted, adjusted.onDisplay(1.25f))
        assertEquals(1.2, adjusted.zoom)
        assertEquals(600.0, adjusted.nativeCoordinates()[2] / adjusted.zoom)
        assertEquals(clip, adjusted.clip)
        assertEquals(layout.localClip, adjusted.localClip)
        assertEquals(0.1, viewport.copy(scale = 0.1f).boundsIn(host, host, 1f).onDisplay(2f).zoom)
        assertEquals(5.0, viewport.copy(scale = 5f).boundsIn(host, host, 2f).onDisplay(1f).zoom)
        assertEquals(0.0, WebViewportConfig().boundsIn(host, host, 1.5f).onDisplay(1.25f).zoom)
    }

    private fun twoToneFrame(): ImageBitmap {
        val image = ImageBitmap(80, 60)
        val canvas = Canvas(image)
        canvas.drawRect(Rect(0f, 0f, 40f, 60f), Paint().apply { color = Color.Red })
        canvas.drawRect(Rect(40f, 0f, 80f, 60f), Paint().apply { color = Color.Blue })
        return image
    }

    @Test
    fun heldAndCoveredFramesUseTheSameCropAndLeaveTheStageWhenReleased() = EventQueue.invokeAndWait {
        val bounds = DesktopBounds(Rect(-10f, 0f, 70f, 60f), Rect(10f, 10f, 50f, 50f), 1f, 1.0)
        var held by mutableStateOf(false)
        var covered by mutableStateOf(false)
        val scene = ImageComposeScene(width = 80, height = 60, density = Density(1f)) {
            val bitmap = remember { twoToneFrame() }
            Box(Modifier.fillMaxSize().background(Color.White)) { FrozenFrame(bitmap, bounds, held, covered) }
        }
        var time = 0L
        fun pixel(x: Int, y: Int) = scene.render(++time).use { it.toComposeImageBitmap().toPixelMap()[x, y] }
        try {
            assertEquals(Color.White, pixel(25, 20))
            held = true
            Snapshot.sendApplyNotifications()
            assertEquals(Color.Red, pixel(20, 10))
            assertEquals(Color.White, pixel(19, 20))
            assertEquals(Color.White, pixel(25, 9))
            held = false
            covered = true
            Snapshot.sendApplyNotifications()
            assertEquals(Color.Blue, pixel(59, 49))
            assertEquals(Color.White, pixel(60, 20))
            assertEquals(Color.White, pixel(55, 50))
            covered = false
            Snapshot.sendApplyNotifications()
            assertEquals(Color.White, pixel(55, 20))
        } finally {
            scene.close()
        }
    }

    @Test
    fun themedInitialLoadRetainsTheEstablishedViewThroughRefreshAndFailure() {
        for (mode in listOf(MachineSignalMode.Dark, MachineSignalMode.Light)) {
            for (scale in listOf(1f, 2f)) {
                EventQueue.invokeAndWait {
                    val fixture = SurfaceFixture(mode, scale)
                    try {
                        fixture.verifyTransitions()
                    } finally {
                        fixture.scene.close()
                    }
                }
            }
        }
    }

    private class SurfaceFixture(initialMode: MachineSignalMode, scale: Float) {
        private var page by mutableStateOf(WebSessionState())
        private var mode by mutableStateOf(initialMode)
        private var generation by mutableStateOf(0)
        private var visible = false
        private var background = Color.Unspecified
        private var mounted: Any? = null
        private var time = 0L
        val scene = ImageComposeScene(
            width = (320 * scale).toInt(),
            height = (120 * scale).toInt(),
            density = Density(scale),
        ) {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = mode) {
                key(generation) { Board() }
            }
        }

        @Composable
        private fun Board() {
            WebViewSurface(page, Modifier.fillMaxSize()) { shown, color ->
                val identity = remember { Any() }
                SideEffect {
                    visible = shown
                    background = color
                    mounted = identity
                }
                if (!shown) return@WebViewSurface
                Box(Modifier.fillMaxSize().background(MachineSignal.colors.surface)) {
                    val style = TextStyle(fontSize = MachineSignal.Type.body, color = MachineSignal.colors.text)
                    BasicText("Retained board", style = style)
                }
            }
        }

        private fun pixels(): IntArray {
            Snapshot.sendApplyNotifications()
            return scene.render(++time * 16_000_000L).use {
                it.toComposeImageBitmap().toPixelMap().buffer.copyOf()
            }
        }

        private fun pending(): IntArray {
            val expected = page
            val image = pixels()
            assertFalse(visible)
            assertTrue(image.all { it == background.toArgb() })
            assertEquals(expected, page)
            return image
        }

        fun verifyTransitions() {
            pending()
            val identity = mounted
            val requested = WebContent.Html("<main>Retained board</main>")
            page = page.copy(requestedContent = requested, loading = true)
            val loading = pending()
            assertSame(identity, mounted)
            page = page.copy(committedUrl = "about:blank")
            assertContentEquals(loading, pending())
            page = page.copy(loading = false, error = "Page unavailable")
            assertContentEquals(loading, pending())
            page = page.copy(error = null)
            val ready = pixels()
            assertTrue(visible)
            assertTrue(ready.any { it != background.toArgb() })
            assertSame(identity, mounted)
            assertSame(requested, page.requestedContent)
            page = page.copy(loading = true)
            assertContentEquals(ready, pixels())
            assertTrue(visible)
            assertSame(identity, mounted)
            page = page.copy(loading = false, error = "Refresh unavailable")
            assertContentEquals(ready, pixels())
            assertTrue(visible)
            assertSame(identity, mounted)
            verifyRemount(identity)
        }

        private fun verifyRemount(identity: Any?) {
            val previousBackground = background
            mode = if (mode == MachineSignalMode.Dark) MachineSignalMode.Light else MachineSignalMode.Dark
            pixels()
            assertTrue(visible)
            assertTrue(background != previousBackground)
            assertSame(identity, mounted)
            generation++
            page = WebSessionState(requestedContent = page.requestedContent, loading = true)
            pending()
            assertNotSame(identity, mounted)
        }
    }
}
