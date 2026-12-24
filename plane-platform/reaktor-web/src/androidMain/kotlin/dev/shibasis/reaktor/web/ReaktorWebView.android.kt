package dev.shibasis.reaktor.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.rememberLease

private class AndroidWebLease(
    val host: AndroidWebViewHost,
    val session: WebSession?,
    private val state: WebViewState,
) : AutoCloseable {
    override fun close() {
        session?.close()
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
    val epoch = LocalIslandEpoch.current
    val androidContext = LocalContext.current
    val lease = key(runtime, options, bridge, androidContext, state) {
        rememberLease(epoch) {
            val host = AndroidWebViewHost(androidContext)
            val session = runCatching { runtime.open(host, options, bridge) }.onFailure(state::fail).getOrNull()
            state.attach(session)
            AndroidWebLease(host, session, state)
        }
    }
    LaunchedEffect(lease.session, content) {
        runCatchingCancellable { lease.session?.load(content) }.onFailure(state::fail)
    }
    if (lease.session != null) {
        key(lease.host) { AndroidView(factory = { lease.host.view }, modifier = modifier) }
    }
}
