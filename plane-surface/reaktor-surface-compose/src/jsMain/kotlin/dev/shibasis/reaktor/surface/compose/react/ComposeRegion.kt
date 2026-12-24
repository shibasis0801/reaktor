@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package dev.shibasis.reaktor.surface.compose.react

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.window.ComposeViewport
import androidx.compose.ui.window.LocalComposeWindow
import dev.shibasis.reaktor.surface.compose.LocalReducedMotion
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.preview.BrowserPreview
import dev.shibasis.reaktor.surface.react.useSurfaceEnvironment
import js.coroutines.awaitCancellation
import org.w3c.dom.HTMLElement
import react.*

/** Mount a Compose Surface region in an ordinary React DOM host.
 * Owns the renderer, resize observation, and disposal across StrictMode replay.
 * Compose 1.12.1's public ComposeViewport returns Unit; its composition-local
 * window is the only disposal handle. This is the sole version-specific access.
 */
fun useComposeRegion(host: RefObject<*>, content: @Composable () -> Unit): Boolean {
    val reactEnv = useSurfaceEnvironment()
    val (latest) = useState { mutableStateOf(content) }
    val (snapshotState) = useState { mutableStateOf(reactEnv.snapshot) }
    val (reducedMotionState) = useState { mutableStateOf(reactEnv.reducedMotion) }
    useLayoutEffect(content) { latest.value = content }
    useLayoutEffect(reactEnv.snapshot) { snapshotState.value = reactEnv.snapshot }
    useLayoutEffect(reactEnv.reducedMotion) { reducedMotionState.value = reactEnv.reducedMotion }
    val (ready, setReady) = useState(false)
    useLayoutEffectOnce {
        val container = host.current.unsafeCast<HTMLElement?>() ?: return@useLayoutEffectOnce
        val region = kotlinx.browser.document.createElement("div") as HTMLElement
        region.style.width = "100%"
        region.style.height = "100%"
        container.appendChild(region)
        var live = true
        var dispose: (() -> Unit)? = null
        var width = region.clientWidth
        var height = region.clientHeight
        var windowWidth = kotlinx.browser.window.innerWidth
        var windowHeight = kotlinx.browser.window.innerHeight
        var pendingResizeRaf: Int? = null
        val measure = {
            val nextWidth = region.clientWidth
            val nextHeight = region.clientHeight
            val nextWindowWidth = kotlinx.browser.window.innerWidth
            val nextWindowHeight = kotlinx.browser.window.innerHeight
            val changed = nextWidth != width || nextHeight != height
            val nativeResize = nextWindowWidth != windowWidth || nextWindowHeight != windowHeight
            width = nextWidth
            height = nextHeight
            windowWidth = nextWindowWidth
            windowHeight = nextWindowHeight
            if (live && changed && !nativeResize && pendingResizeRaf == null) {
                pendingResizeRaf = kotlinx.browser.window.requestAnimationFrame {
                    pendingResizeRaf = null
                    if (live) kotlinx.browser.window.dispatchEvent(org.w3c.dom.events.Event("resize"))
                }
            }
        }
        val observer = js("new ResizeObserver(measure)")
        observer.observe(region)
        val refocus = { frames: Int ->
            repeat(frames) { frame ->
                kotlinx.browser.window.setTimeout({
                    if (live && kotlinx.browser.document.activeElement === kotlinx.browser.document.body) {
                        val nodes = region.querySelectorAll("*")
                        val canvas: dynamic = (0 until nodes.length).map { nodes.item(it).asDynamic().shadowRoot?.querySelector("canvas") }.firstOrNull { it != null }
                        canvas?.focus(js("({ preventScroll: true })"))
                    }
                }, 16 * frame)
            }
        }
        val tab: (dynamic) -> Unit = { event -> if (event.key == "Tab") refocus(3) }
        val typed: (dynamic) -> Unit = { event ->
            val origin: dynamic = event.composedPath()[0]
            if (event.relatedTarget == null && (origin?.tagName == "TEXTAREA" || origin?.tagName == "INPUT")) refocus(3)
        }
        region.addEventListener("keydown", tab, true)
        region.addEventListener("focusout", typed, true)
        ComposeViewport(region) {
            val window = LocalComposeWindow.current
            val fonts = LocalFontFamilyResolver.current
            remember(fonts) { fonts.resolve(KeyGlyphs) }
            LaunchedEffect(window) {
                if (live) {
                    dispose = { window?.dispose() }
                    setReady(true)
                } else {
                    window?.dispose()
                    region.remove()
                }
            }
            if (live) {
                CompositionLocalProvider(
                    LocalThemeSnapshot provides snapshotState.value,
                    LocalReducedMotion provides reducedMotionState.value,
                ) {
                    BrowserPreview(region) { latest.value() }
                }
            }
        }
        awaitCancellation {
            live = false
            pendingResizeRaf?.let { kotlinx.browser.window.cancelAnimationFrame(it) }
            pendingResizeRaf = null
            observer.disconnect()
            region.removeEventListener("keydown", tab, true)
            region.removeEventListener("focusout", typed, true)
            dispose?.invoke()
            region.remove()
        }
    }
    return ready
}
