package dev.shibasis.reaktor.web

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.rememberLease
import dev.shibasis.reaktor.web.theme.buildWebThemeCssVariables

private class BrowserWebLease(
    val container: dynamic,
    val session: WebSession?,
    private val state: WebViewState,
) : AutoCloseable {
    override fun close() {
        session?.close()
        container.remove()
        state.detach(session)
    }
}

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
    val global: dynamic = js("globalThis")
    val density = LocalDensity.current.density
    val epoch = LocalIslandEpoch.current
    val theme = LocalThemeSnapshot.current
    val safeArea = rememberWebSafeAreaInsets()
    val lease = key(runtime, options, bridge, state) {
        rememberLease(epoch) {
            val container: dynamic = global.document.createElement("div").also { element: dynamic ->
                element.style.position = "fixed"
                element.style.overflow = "hidden"
                element.style.display = "none"
                global.document.body.appendChild(element)
            }
            val host = BrowserWebViewHost(container)
            val session = runCatching { runtime.open(host, options, bridge) }.onFailure(state::fail).getOrNull()
            state.attach(session)
            BrowserWebLease(container, session, state)
        }
    }
    LaunchedEffect(lease.container, theme, safeArea) {
        val variables = buildWebThemeCssVariables(theme, safeArea)
        val scheme = if (theme.schema.dark) "dark" else "light"
        variables.forEach { (name, value) -> lease.container.style.setProperty(name, value) }
        lease.container.style.colorScheme = scheme
        lease.container.dataset.surfaceTheme = theme.id
        lease.container.dataset.surfaceScheme = scheme
    }
    LaunchedEffect(lease.session, content) {
        runCatchingCancellable { lease.session?.load(content) }.onFailure(state::fail)
    }
    Box(modifier.onGloballyPositioned { layout ->
        val rect = layout.boundsInWindow()
        lease.container.style.left = (rect.left / density).toString() + "px"
        lease.container.style.top = (rect.top / density).toString() + "px"
        lease.container.style.width = (rect.width / density).toString() + "px"
        lease.container.style.height = (rect.height / density).toString() + "px"
        lease.container.style.display = if (rect.width > 0 && rect.height > 0 && lease.session != null) "block" else "none"
    })
}
