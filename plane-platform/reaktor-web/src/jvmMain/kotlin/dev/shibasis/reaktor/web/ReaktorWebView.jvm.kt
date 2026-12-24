package dev.shibasis.reaktor.web

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.LocalOverlayHost
import dev.shibasis.reaktor.surface.compose.rememberLease
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.web.desktop.DesktopBounds
import dev.shibasis.reaktor.web.desktop.boundsIn
import dev.shibasis.reaktor.web.surface.WebSurfacePhase
import dev.shibasis.reaktor.web.surface.webSurfacePhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private class DesktopWebLease(
    val panel: DesktopWebView,
    private val state: WebViewState,
) : AutoCloseable {
    override fun close() {
        val previous = panel.session
        panel.close()
        state.detach(previous)
    }
}

/**
 * A heavyweight peer paints above Compose. Under an overlay it yields its footprint to the cached
 * frame while the native page keeps its full geometry, session and scroll position.
 */
@Composable
internal actual fun PlatformWebView(
    runtime: WebRuntime,
    content: WebContent,
    modifier: Modifier,
    state: WebViewState,
    options: WebViewOptions,
    bridge: WebBridge?,
    viewport: WebViewportConfig,
) {
    val epoch = LocalIslandEpoch.current
    val lease = key(runtime, options, bridge, state) {
        rememberLease(epoch) {
            DesktopWebLease(DesktopWebView(runtime, content, options, bridge), state)
        }
    }
    val panel = lease.panel
    val session by panel.sessionState.collectAsState()
    val page = session?.state?.collectAsState()?.value ?: WebSessionState(loading = true)
    val attached by panel.attached.collectAsState()
    val held by state.held.collectAsState()
    val overlays = LocalOverlayHost.current
    val density = LocalDensity.current.density
    var host by remember(panel) { mutableStateOf<Rect?>(null) }
    var area by remember(panel) { mutableStateOf(Rect.Zero) }
    val bounds = host?.let { viewport.boundsIn(it, area, density) }
    val covered = overlays != null && bounds != null && !bounds.clip.isEmpty && overlays.covers(bounds.clip)
    val frame = rememberFrame(panel, session, page, attached && !covered && !held)
    LaunchedEffect(panel, state) { panel.sessionState.collect { state.attach(it) } }
    LaunchedEffect(panel, state) { panel.failures.collect { state.fail(it) } }
    LaunchedEffect(panel, content) { panel.load(content) }
    key(panel) {
        val positioned = modifier.onGloballyPositioned {
            host = Rect(it.positionInWindow(), it.size.toSize())
            area = it.boundsInWindow()
        }
        WebViewSurface(page, positioned) { shown, color ->
            val showing = shown && !covered && !held
            if (shown) FrozenFrame(frame, bounds, held, covered)
            val awtBackground = java.awt.Color(color.toArgb(), true)
            SwingPanel(
                factory = {
                    panel.apply {
                        background = awtBackground
                        place(bounds, showing)
                    }
                },
                modifier = canvasModifier(bounds, showing, attached),
                update = {
                    it.background = awtBackground
                    it.place(bounds, showing)
                },
            )
        }
    }
}

@Composable
private fun rememberFrame(
    panel: DesktopWebView,
    session: WebSession?,
    page: WebSessionState,
    visible: Boolean,
): ImageBitmap? {
    var bitmap by remember(panel, session, page.epoch) { mutableStateOf<ImageBitmap?>(null) }
    val refresh by panel.frameRequests.collectAsState()
    val ready = visible && !page.loading && !page.closed && page.error == null && page.committedUrl != null
    LaunchedEffect(session, page.epoch, ready, refresh) {
        if (session == null || !ready || NativeWebView.platform != "macos") return@LaunchedEffect
        if (bitmap == null) session.captureFrame()?.let { bitmap = it }
        delay(200)
        session.captureFrame()?.let { bitmap = it }
    }
    return bitmap
}

private suspend fun WebSession.captureFrame(): ImageBitmap? = withContext(Dispatchers.Default) {
    runCatchingCancellable {
        snapshot()?.let { png -> Image.makeFromEncoded(png).use { it.toComposeImageBitmap() } }
    }.getOrNull()
}

@Composable
internal fun FrozenFrame(bitmap: ImageBitmap?, bounds: DesktopBounds?, held: Boolean, covered: Boolean) {
    if (!held && !covered) return
    if (bitmap == null || bounds == null) return
    Canvas(Modifier.fillMaxSize()) {
        val clip = bounds.localClip
        if (clip.isEmpty) return@Canvas
        clipRect(clip.left, clip.top, clip.right, clip.bottom) {
            val size = IntSize(bounds.page.width.roundToInt(), bounds.page.height.roundToInt())
            drawImage(bitmap, dstSize = size)
        }
    }
}

/** Keep the heavyweight AWT peer inside the visible stage, including on a partially panned page. */
private fun canvasModifier(bounds: DesktopBounds?, showing: Boolean, attached: Boolean): Modifier {
    if (!attached || bounds == null) return Modifier.fillMaxSize()
    if (!showing || bounds.clip.isEmpty) return Modifier.size(0.dp)
    val clip = bounds.localClip
    val x = ceil(clip.left).toInt()
    val y = ceil(clip.top).toInt()
    val width = (floor(clip.right) - x).coerceAtLeast(0f)
    val height = (floor(clip.bottom) - y).coerceAtLeast(0f)
    return Modifier.absoluteOffset { IntOffset(x, y) }.requiredSize(
        (width / bounds.density).dp,
        (height / bounds.density).dp,
    )
}

@Composable
internal fun WebViewSurface(
    page: WebSessionState,
    modifier: Modifier = Modifier,
    content: @Composable (Boolean, Color) -> Unit,
) {
    var presented by remember { mutableStateOf(false) }
    val phase = webSurfacePhase(page, null, presented)
    SideEffect { if (phase == WebSurfacePhase.Ready) presented = true }
    Box(modifier.background(MachineSignal.colors.canvas)) {
        content(phase.showsPage, MachineSignal.colors.canvas)
    }
}
