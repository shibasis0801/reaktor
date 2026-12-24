package dev.shibasis.reaktor.web

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AndroidWebViewHost(private val context: Context) : WebViewHost {
    private var controller: AndroidWebController? = null
    val view: FrameLayout get() = requireNotNull(controller).container
    override fun create(): WebViewController {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Create Android WebViews on the UI thread" }
        check(controller == null) { "An Android host owns one view" }
        return AndroidWebController(context).also { controller = it }
    }
}

private class AndroidWebController(private val androidContext: Context) : WebViewController {
    val container = FrameLayout(androidContext)
    private var view = WebView(androidContext)
    private var terminated = false
    private var desiredContent: WebContent? = null
    private var zoom = 1.0
    init { container.addView(view, FrameLayout.LayoutParams(-1, -1)) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var context: WebHostContext
    private var app: WebApp? = null
    private var profile: String? = null
    private var ephemeral = false
    @Volatile private var closed = false
    private var messageListener = false
    private val evaluations = mutableSetOf<CompletableDeferred<JsonElement>>()
    override val features: Set<WebFeature> = buildSet {
        addAll(setOf(WebFeature.Bundles, WebFeature.Evaluation, WebFeature.Navigation, WebFeature.History, WebFeature.Zoom, WebFeature.PersistentProfile, WebFeature.Downloads))
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) add(WebFeature.Bridge)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) add(WebFeature.EphemeralProfile)
    }

    override fun configure(context: WebHostContext) {
        this.context = context
        if (context.options.debug) WebView.setWebContentsDebuggingEnabled(true)
        val ephemeralFallback = configureProfile(context.options.profile)
        configureSettings(ephemeralFallback)
        configureCookies(ephemeralFallback)
        view.webViewClient = createWebViewClient(context)
        view.webChromeClient = createWebChromeClient()
        view.setDownloadListener { url, _, disposition, mime, _ ->
            context.download(WebDownload(url, URLUtil.guessFileName(url, disposition, mime), mime.orEmpty()))
        }
    }

    private fun configureProfile(requested: WebProfile): Boolean = when (requested) {
        WebProfile.Browser -> throw WebUnavailable(
            WebFeature.BrowserStorage,
            "Browser storage is only available in iframe hosts",
        )

        WebProfile.Ephemeral -> if (WebFeature.EphemeralProfile in features) {
            ephemeral = true
            profile = "reaktor-ephemeral-" + UUID.randomUUID()
            WebViewCompat.setProfile(view, requireNotNull(profile))
            false
        } else {
            ephemeral = false
            profile = null
            view.clearHistory()
            view.clearFormData()
            true
        }

        is WebProfile.Persistent -> {
            if (requested.id != "default") {
                if (WebFeature.EphemeralProfile !in features) {
                    throw WebUnavailable(
                        WebFeature.PersistentProfile,
                        "Independent Android profiles need multi-profile support",
                    )
                }
                profile = "reaktor-" + requested.id
                WebViewCompat.setProfile(view, requireNotNull(profile))
            }
            false
        }
    }

    private fun configureSettings(ephemeralFallback: Boolean) {
        view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        view.setBackgroundColor(Color.TRANSPARENT)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = if (ephemeralFallback) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        }
    }

    private fun configureCookies(ephemeralFallback: Boolean) {
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        val allowThirdParty = !ephemeralFallback && context.options.profile is WebProfile.Persistent
        cookies.setAcceptThirdPartyCookies(view, allowThirdParty)
    }

    private fun createWebViewClient(context: WebHostContext): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !context.allowsNavigation(request.url.toString())
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            interceptBundleRequest(request)
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            evaluations.toList().forEach { it.cancel() }
            context.navigationStarted(url)
        }
        override fun onPageCommitVisible(view: WebView, url: String) {
            context.navigationCommitted(url, view.title.orEmpty(), view.canGoBack(), view.canGoForward())
        }
        override fun onPageFinished(view: WebView, url: String) {
            if (context.options.profile is WebProfile.Persistent) {
                CookieManager.getInstance().flush()
            }
            context.navigationCommitted(url, view.title.orEmpty(), view.canGoBack(), view.canGoForward())
            context.navigationFinished()
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) context.navigationFinished(error.description.toString())
        }
        override fun onReceivedSslError(view: WebView, callback: SslErrorHandler, error: SslError) {
            val rawUrl: String? = error.url
            val lookupUrl = tlsPinLookupUrl(rawUrl)
            val expectedPin = lookupUrl?.let(context.options.policy::expectedSpkiPin)
            if (expectedPin != null && matchesExpectedSpkiPin(error, expectedPin)) {
                callback.proceed()
            } else {
                callback.cancel()
                if (rawUrl == null || !rawUrl.startsWith("wss://", ignoreCase = true)) {
                    context.navigationFinished("TLS validation failed")
                }
            }
        }
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            evaluations.toList().forEach { it.cancel() }
            terminated = true
            container.removeView(view)
            view.destroy()
            context.rendererTerminated()
            return true
        }
    }

    private fun interceptBundleRequest(request: WebResourceRequest): WebResourceResponse? {
        val bundle = app ?: return null
        val address = request.url.toString()
        if (webOrigin(address) != bundle.origin) {
            return if (webOrigin(address) !in bundle.networkOrigins) denied() else null
        }
        if (request.method != "GET") return denied()
        return try {
            val prefix = "/${bundle.revision}"
            val path = request.url.encodedPath.orEmpty()
            if (!path.startsWith("$prefix/")) return denied()
            val asset = bundle.assets.read(webAssetPath(path.removePrefix(prefix)))
            if (asset == null) {
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    404,
                    "Not Found",
                    emptyMap(),
                    ByteArrayInputStream("Asset not found".toByteArray()),
                )
            } else {
                WebResourceResponse(
                    asset.mimeType,
                    "UTF-8",
                    200,
                    "OK",
                    mapOf(
                        "Content-Security-Policy" to bundle.contentSecurityPolicy,
                        "X-Content-Type-Options" to "nosniff",
                        "Referrer-Policy" to "no-referrer",
                        "Permissions-Policy" to
                            "camera=(), microphone=(), geolocation=(), clipboard-read=(), clipboard-write=()",
                    ),
                    ByteArrayInputStream(asset.bytes),
                )
            }
        } catch (_: Exception) {
            denied()
        }
    }

    private fun createWebChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) {
            request.deny()
        }
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            callback.invoke(origin, false, false)
        }
        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams,
        ): Boolean {
            callback.onReceiveValue(null)
            return true
        }
        override fun onCreateWindow(
            view: WebView,
            dialog: Boolean,
            gesture: Boolean,
            result: Message,
        ): Boolean = handleCreateWindow(view, result)
    }

    private fun handleCreateWindow(parentView: WebView, result: Message): Boolean {
        if (closed) return false
        val hit = parentView.hitTestResult
        val hitUrl = hit.extra?.takeIf {
            hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE && it.isNotBlank()
        }
        if (hitUrl != null) {
            if (context.allowsNavigation(hitUrl)) parentView.loadUrl(hitUrl)
            return false
        }
        return redirectPopupToMainView(parentView, result)
    }

    private fun redirectPopupToMainView(parentView: WebView, result: Message): Boolean {
        val transport = result.obj as? WebView.WebViewTransport ?: return false
        val popupView = WebView(androidContext).apply {
            settings.javaScriptEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
        }
        val resolved = AtomicBoolean(false)
        val cleanup = Runnable { disposePopupView(popupView, resolved) }
        val onUrl: (String?) -> Unit = { candidateUrl ->
            if (!candidateUrl.isNullOrBlank() &&
                candidateUrl != "about:blank" &&
                resolved.compareAndSet(false, true)
            ) {
                handler.removeCallbacks(cleanup)
                forwardPopupUrl(parentView, popupView, candidateUrl)
            }
        }
        popupView.webViewClient = createPopupRedirectClient(onUrl)
        handler.postDelayed(cleanup, POPUP_TRANSPORT_TIMEOUT_MILLIS)
        transport.webView = popupView
        result.sendToTarget()
        return true
    }

    private fun createPopupRedirectClient(onUrl: (String?) -> Unit): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(popup: WebView, request: WebResourceRequest): Boolean {
            onUrl(request.url?.toString())
            return true
        }

        override fun shouldInterceptRequest(popup: WebView, request: WebResourceRequest): WebResourceResponse {
            if (request.isForMainFrame) onUrl(request.url?.toString())
            return denied()
        }

        override fun onPageStarted(popup: WebView, url: String?, favicon: Bitmap?) {
            onUrl(url)
        }
    }

    private fun forwardPopupUrl(parentView: WebView, popupView: WebView, url: String) {
        handler.post {
            if (!closed && context.allowsNavigation(url)) parentView.loadUrl(url)
            runCatching {
                popupView.stopLoading()
                popupView.destroy()
            }
        }
    }

    private fun disposePopupView(popupView: WebView, resolved: AtomicBoolean) {
        if (!resolved.compareAndSet(false, true)) return
        runCatching {
            popupView.stopLoading()
            popupView.destroy()
        }
    }

    override fun load(content: WebContent) = onMain {
        desiredContent = content
        if (messageListener) {
            WebViewCompat.removeWebMessageListener(view, "ReaktorNative")
            messageListener = false
        }
        app = (content as? WebContent.Bundle)?.app
        val bundle = app
        if (bundle != null && WebFeature.Bridge in features) {
            WebViewCompat.addWebMessageListener(view, "ReaktorNative", setOf(bundle.origin)) { nativeView, message, source, mainFrame, _ ->
                val url = nativeView.url ?: return@addWebMessageListener
                if (mainFrame && webOrigin(source.toString()) == bundle.origin && webOrigin(url) == bundle.origin)
                    message.data?.let { context.message(it, url, true) }
            }
            messageListener = true
        }
        when (content) {
            is WebContent.Url -> view.loadUrl(content.url)
            is WebContent.Html -> view.loadDataWithBaseURL(null, content.html, "text/html", "UTF-8", null)
            is WebContent.Bundle -> view.loadUrl(content.app.origin + "/" + content.app.revision + content.app.entrypoint)
        }
    }
    override fun executeJavaScript(script: String) = onMain { view.evaluateJavascript(script, null) }
    override suspend fun evaluate(script: String): JsonElement {
        val result = CompletableDeferred<JsonElement>()
        onMain {
            evaluations += result
            view.evaluateJavascript(script) { value ->
                evaluations -= result
                if (!closed) runCatching { Json.parseToJsonElement(value ?: "null") }
                    .onSuccess { result.complete(it) }.onFailure { result.completeExceptionally(it) }
            }
        }
        try { return result.await() } finally { onMainIfOpen { evaluations -= result } }
    }
    override fun reload() = onMain {
        if (terminated) {
            terminated = false
            messageListener = false
            if (ephemeral) profile?.let { ProfileStore.getInstance().deleteProfile(it) }
            view = WebView(androidContext)
            container.addView(view, FrameLayout.LayoutParams(-1, -1))
            configure(context)
            desiredContent?.let(::load)
            view.zoomBy(zoom.toFloat())
        } else view.reload()
    }
    override fun back() = onMain { view.goBack() }
    override fun forward() = onMain { view.goForward() }
    override fun focus() = onMain { view.requestFocus(); Unit }
    override fun zoom(factor: Double) = onMain { view.zoomBy((factor / zoom).toFloat()); zoom = factor }
    override fun openDevTools(): Unit = throw WebUnavailable(WebFeature.DevTools, "Inspect Android WebViews through the developer device tools")
    private fun onMain(action: () -> Unit) {
        check(!closed) { "Android WebView is closed" }
        if (Looper.myLooper() == Looper.getMainLooper()) action() else handler.post { if (!closed) action() }
    }
    private fun onMainIfOpen(action: () -> Unit) { if (!closed) onMain(action) }
    override fun close() {
        if (closed) return
        closed = true
        val release = {
            evaluations.toList().forEach { it.cancel() }
            evaluations.clear()
            try {
                if (!terminated) {
                    if (messageListener) WebViewCompat.removeWebMessageListener(view, "ReaktorNative")
                    view.stopLoading()
                    view.loadUrl("about:blank")
                    view.removeAllViews()
                    view.destroy()
                }
            } finally {
                container.removeAllViews()
                if (ephemeral) profile?.let { ProfileStore.getInstance().deleteProfile(it) }
            }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) release() else handler.post { release() }
    }
    private fun denied() = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Forbidden",
        emptyMap(),
        ByteArrayInputStream("Denied".toByteArray()),
    )
}

private const val HEX_DIGITS = "0123456789abcdef"
private const val POPUP_TRANSPORT_TIMEOUT_MILLIS = 3_000L

private fun tlsPinLookupUrl(url: String?): String? {
    val candidate = url?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return if (candidate.startsWith("wss://", ignoreCase = true)) {
        "https://" + candidate.substring(6)
    } else {
        candidate
    }
}

private fun matchesExpectedSpkiPin(error: SslError, expectedPin: String): Boolean {
    val presentedPin = extractLeafCertificate(error)?.let(::spkiPinSha256) ?: return false
    return MessageDigest.isEqual(
        expectedPin.toByteArray(Charsets.UTF_8),
        presentedPin.toByteArray(Charsets.UTF_8),
    )
}

private fun extractLeafCertificate(error: SslError): X509Certificate? {
    val certificate: SslCertificate = error.certificate ?: return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        return certificate.x509Certificate
    }
    val encoded = SslCertificate.saveState(certificate)?.getByteArray("x509-certificate") ?: return null
    return runCatching {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(encoded)) as? X509Certificate
    }.getOrNull()
}

private fun spkiPinSha256(certificate: X509Certificate): String? {
    val spki = certificate.publicKey?.encoded ?: return null
    val digest = MessageDigest.getInstance("SHA-256").digest(spki)
    return "sha256:${digest.toLowerHex()}"
}

private fun ByteArray.toLowerHex(): String {
    val chars = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and 0xFF
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
    }
    return chars.concatToString()
}
