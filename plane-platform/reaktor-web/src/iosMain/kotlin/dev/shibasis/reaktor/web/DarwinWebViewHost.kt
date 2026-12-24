@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.web

import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSJSONSerialization
import platform.Foundation.NSJSONWritingFragmentsAllowed
import platform.Foundation.NSLocalizedDescriptionKey
import platform.Foundation.NSNull
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLProtectionSpace
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengeDisposition
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.serverTrust
import platform.Security.SecCertificateCopyData
import platform.Security.SecCertificateRef
import platform.Security.SecTrustCopyCertificateChain
import platform.Security.SecTrustGetCertificateAtIndex
import platform.Security.SecTrustRef
import platform.UIKit.UIColor
import platform.WebKit.WKAudiovisualMediaTypeNone
import platform.WebKit.WKFrameInfo
import platform.WebKit.WKMediaCaptureType
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
import platform.WebKit.WKPermissionDecision
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKSecurityOrigin
import platform.WebKit.WKUIDelegateProtocol
import platform.WebKit.WKURLSchemeHandlerProtocol
import platform.WebKit.WKURLSchemeTaskProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.WebKit.WKWindowFeatures
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

class DarwinWebViewHost : WebViewHost {
    private var controller: DarwinWebController? = null
    val view: WKWebView get() = requireNotNull(controller).view
    override fun create(): WebViewController {
        check(NSThread.isMainThread) { "Create Apple WebViews on the UI thread" }
        check(controller == null) { "An Apple host owns one view" }
        return DarwinWebController().also { controller = it }
    }
}

private class DarwinWebController : WebViewController {
    lateinit var view: WKWebView
        private set
    private lateinit var context: WebHostContext
    private var app: WebApp? = null
    private var closed = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val resourceTasks = mutableSetOf<WKURLSchemeTaskProtocol>()
    private val evaluations = mutableSetOf<CompletableDeferred<JsonElement>>()
    override val features = setOf(
        WebFeature.Bundles, WebFeature.Bridge, WebFeature.Evaluation, WebFeature.Navigation,
        WebFeature.History, WebFeature.Zoom, WebFeature.EphemeralProfile, WebFeature.PersistentProfile, WebFeature.Downloads,
    )

    private val navigation = object : NSObject(), WKNavigationDelegateProtocol {
        @ObjCSignatureOverride
        override fun webView(
            webView: WKWebView,
            decidePolicyForNavigationAction: WKNavigationAction,
            decisionHandler: (WKNavigationActionPolicy) -> Unit,
        ) {
            val url = decidePolicyForNavigationAction.request.URL?.absoluteString.orEmpty()
            val canonicalUrl = canonical(url)
            if (!context.allowsNavigation(canonicalUrl)) {
                decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
                return
            }
            if (decidePolicyForNavigationAction.targetFrame == null) {
                if (url.isNotEmpty() && canonicalUrl != "about:blank") {
                    webView.loadRequest(decidePolicyForNavigationAction.request)
                }
                decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
                return
            }
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyAllow)
        }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didStartProvisionalNavigation: WKNavigation?) {
            evaluations.toList().forEach { it.cancel() }
            context.navigationStarted(webView.URL?.absoluteString?.let(::canonical))
        }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didCommitNavigation: WKNavigation?) { committed() }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) { committed(); context.navigationFinished() }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
            context.navigationFinished(withError.localizedDescription)
        }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
            context.navigationFinished(withError.localizedDescription)
        }
        override fun webViewWebContentProcessDidTerminate(webView: WKWebView) { context.rendererTerminated() }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, decidePolicyForNavigationResponse: WKNavigationResponse, decisionHandler: (WKNavigationResponsePolicy) -> Unit) {
            if (!decidePolicyForNavigationResponse.canShowMIMEType) {
                val response = decidePolicyForNavigationResponse.response
                context.download(WebDownload(response.URL?.absoluteString?.let(::canonical).orEmpty(), response.suggestedFilename.orEmpty(), response.MIMEType.orEmpty()))
                decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyCancel)
            } else decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow)
        }

        @ObjCSignatureOverride
        override fun webView(
            webView: WKWebView,
            didReceiveAuthenticationChallenge: NSURLAuthenticationChallenge,
            completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit,
        ) {
            handleAuthenticationChallenge(context, didReceiveAuthenticationChallenge, completionHandler)
        }
    }
    private val messages = object : NSObject(), WKScriptMessageHandlerProtocol {
        override fun userContentController(userContentController: WKUserContentController, didReceiveScriptMessage: WKScriptMessage) {
            val source = didReceiveScriptMessage.frameInfo.request.URL?.absoluteString ?: return
            val body = didReceiveScriptMessage.body as? String ?: return
            if (!closed) context.message(body, canonical(source), didReceiveScriptMessage.frameInfo.mainFrame)
        }
    }
    private val permissions = object : NSObject(), WKUIDelegateProtocol {
        @ObjCSignatureOverride
        override fun webView(
            webView: WKWebView,
            createWebViewWithConfiguration: WKWebViewConfiguration,
            forNavigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures,
        ): WKWebView? {
            val url = forNavigationAction.request.URL?.absoluteString.orEmpty()
            val canonicalUrl = canonical(url)
            if (forNavigationAction.targetFrame == null &&
                url.isNotEmpty() &&
                canonicalUrl != "about:blank" &&
                context.allowsNavigation(canonicalUrl)
            ) {
                webView.loadRequest(forNavigationAction.request)
            }
            return null
        }

        @ObjCSignatureOverride
        override fun webView(
            webView: WKWebView,
            requestMediaCapturePermissionForOrigin: WKSecurityOrigin,
            initiatedByFrame: WKFrameInfo,
            type: WKMediaCaptureType,
            decisionHandler: (WKPermissionDecision) -> Unit,
        ) {
            decisionHandler(WKPermissionDecision.WKPermissionDecisionDeny)
        }
    }
    private val scheme = object : NSObject(), WKURLSchemeHandlerProtocol {
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, startURLSchemeTask: WKURLSchemeTaskProtocol) {
            resourceTasks += startURLSchemeTask
            val url = startURLSchemeTask.request.URL
            val bundle = app
            scope.launch {
                val asset = runCatching {
                    require(url?.scheme == "reaktor-app" && url.host == bundle?.id)
                    val prefix = "/${requireNotNull(bundle).revision}"
                    val path = url?.path.orEmpty()
                    require(path.startsWith("$prefix/"))
                    bundle.assets.read(webAssetPath(path.removePrefix(prefix))) ?: error("Asset not found")
                }
                withContext(Dispatchers.Main) {
                    if (closed || !resourceTasks.remove(startURLSchemeTask)) return@withContext
                    asset.fold(onSuccess = {
                        val headers = mapOf<Any?, String>("Content-Type" to it.mimeType, "Content-Security-Policy" to requireNotNull(bundle).contentSecurityPolicy,
                            "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer")
                        val response = NSHTTPURLResponse(requireNotNull(url), 200, "HTTP/1.1", headers)
                        startURLSchemeTask.didReceiveResponse(response)
                        startURLSchemeTask.didReceiveData(it.bytes.toData())
                        startURLSchemeTask.didFinish()
                    }, onFailure = {
                        startURLSchemeTask.didFailWithError(NSError("reaktor.web.asset", 404, mapOf(NSLocalizedDescriptionKey to "Bundle asset unavailable")))
                    })
                }
            }
        }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, stopURLSchemeTask: WKURLSchemeTaskProtocol) { resourceTasks -= stopURLSchemeTask }
    }

    override fun configure(context: WebHostContext) {
        this.context = context
        val configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = when (val profile = context.options.profile) {
            WebProfile.Browser -> throw WebUnavailable(WebFeature.BrowserStorage, "Browser storage is only available in iframe hosts")
            WebProfile.Ephemeral -> WKWebsiteDataStore.nonPersistentDataStore()
            is WebProfile.Persistent -> if (profile.id == "default") WKWebsiteDataStore.defaultDataStore()
            else {
                if (NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion } < 17) throw WebUnavailable(WebFeature.PersistentProfile, "Independent Apple profiles require iOS 17")
                WKWebsiteDataStore.dataStoreForIdentifier(NSUUID(profile.id))
            }
        }
        configuration.allowsInlineMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = WKAudiovisualMediaTypeNone
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        configuration.setURLSchemeHandler(scheme, "reaktor-app")
        configuration.userContentController.addScriptMessageHandler(messages, "reaktor")
        view = WKWebView(CGRectZero.readValue(), configuration)
        view.opaque = false
        view.backgroundColor = UIColor.clearColor
        view.scrollView.backgroundColor = UIColor.clearColor
        view.navigationDelegate = navigation
        view.UIDelegate = permissions
        if (NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion >= 17 }) view.inspectable = context.options.debug
        view.allowsBackForwardNavigationGestures = true
    }

    private fun canonical(url: String): String {
        val bundle = app ?: return url
        val prefix = "reaktor-app://${bundle.id}/${bundle.revision}/"
        return if (url.startsWith(prefix)) bundle.origin + "/" + bundle.revision + "/" + url.removePrefix(prefix) else url
    }
    private fun committed() {
        val url = view.URL?.absoluteString ?: return
        context.navigationCommitted(canonical(url), view.title.orEmpty(), view.canGoBack, view.canGoForward)
    }
    override fun load(content: WebContent) = onMain {
        app = (content as? WebContent.Bundle)?.app
        when (content) {
            is WebContent.Url -> view.loadRequest(NSURLRequest(NSURL(string = content.url)))
            is WebContent.Html -> view.loadHTMLString(content.html, null)
            is WebContent.Bundle -> view.loadRequest(NSURLRequest(NSURL(string = "reaktor-app://${content.app.id}/${content.app.revision}${content.app.entrypoint}")))
        }
    }
    override fun executeJavaScript(script: String) = onMain { view.evaluateJavaScript(script, null) }
    override suspend fun evaluate(script: String): JsonElement {
        val result = CompletableDeferred<JsonElement>()
        onMain {
            evaluations += result
            view.evaluateJavaScript(script) { value, error ->
                evaluations -= result
                if (closed) result.cancel()
                else if (error != null) result.completeExceptionally(IllegalStateException(error.localizedDescription))
                else runCatching {
                    if (value == null || value is NSNull) JsonNull
                    else {
                        val data = requireNotNull(NSJSONSerialization.dataWithJSONObject(value, NSJSONWritingFragmentsAllowed, null))
                        Json.parseToJsonElement(data.bytes?.readBytes(data.length.toInt())?.decodeToString() ?: "null")
                    }
                }.onSuccess { result.complete(it) }.onFailure { result.completeExceptionally(it) }
            }
        }
        try { return result.await() } finally { if (!closed) onMain { evaluations -= result } }
    }
    override fun reload() = onMain { view.reload(); Unit }
    override fun back() = onMain { view.goBack(); Unit }
    override fun forward() = onMain { view.goForward(); Unit }
    override fun focus() = onMain { view.becomeFirstResponder(); Unit }
    override fun zoom(factor: Double) = onMain { view.pageZoom = factor }
    override fun openDevTools(): Unit = throw WebUnavailable(WebFeature.DevTools, "Use Safari's Develop menu to inspect Apple WebViews")
    private fun onMain(action: () -> Unit) {
        check(!closed) { "Apple WebView is closed" }
        if (NSThread.isMainThread) action() else dispatch_async(dispatch_get_main_queue()) { if (!closed) action() }
    }
    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        val release = {
            evaluations.toList().forEach { it.cancel() }
            evaluations.clear()
            resourceTasks.clear()
            if (this::view.isInitialized) {
                view.stopLoading()
                view.navigationDelegate = null
                view.UIDelegate = null
                view.configuration.userContentController.removeScriptMessageHandlerForName("reaktor")
                view.removeFromSuperview()
            }
        }
        if (NSThread.isMainThread) release() else dispatch_async(dispatch_get_main_queue(), release)
    }
}

private const val DARWIN_HEX_DIGITS = "0123456789abcdef"

private fun handleAuthenticationChallenge(
    context: WebHostContext,
    challenge: NSURLAuthenticationChallenge,
    completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit,
) {
    val space = challenge.protectionSpace
    if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust) {
        completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
        return
    }
    val expectedPin = context.options.policy.expectedSpkiPin(serverTrustOrigin(space))
    if (expectedPin == null) {
        completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
        return
    }
    val trust = space.serverTrust
    val presentedPin = trust?.let(::leafCertificateSpkiPin)
    if (trust != null && presentedPin != null && constantTimeEquals(expectedPin, presentedPin)) {
        completionHandler(NSURLSessionAuthChallengeUseCredential, NSURLCredential.create(trust = trust))
    } else {
        completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
    }
}

private fun serverTrustOrigin(space: NSURLProtectionSpace): String {
    val rawHost = space.host
    val host = if (':' in rawHost && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
    val port = space.port.toInt()
    val portSuffix = if (port == 0 || port == 443) "" else ":$port"
    return "https://$host$portSuffix"
}

private fun leafCertificateSpkiPin(trust: SecTrustRef): String? {
    val leafDer = leafCertificateDer(trust) ?: return null
    val spkiDer = extractCertificateSpkiDer(leafDer) ?: return null
    return "sha256:${sha256LowerHex(spkiDer)}"
}

private fun leafCertificateDer(trust: SecTrustRef): ByteArray? {
    val fromChain = leafCertificateFromChain(trust)
    if (fromChain != null) return fromChain
    val fallback = SecTrustGetCertificateAtIndex(trust, 0) ?: return null
    return certificateDer(fallback)
}

private fun leafCertificateFromChain(trust: SecTrustRef): ByteArray? {
    val chain = SecTrustCopyCertificateChain(trust) ?: return null
    try {
        if (CFArrayGetCount(chain) <= 0L) return null
        val entry = CFArrayGetValueAtIndex(chain, 0L) ?: return null
        return certificateDer(entry.reinterpret())
    } finally {
        CFRelease(chain)
    }
}

private fun certificateDer(certificate: SecCertificateRef): ByteArray? {
    val data = SecCertificateCopyData(certificate) ?: return null
    try {
        val length = CFDataGetLength(data).toInt()
        if (length <= 0) return null
        return CFDataGetBytePtr(data)?.readBytes(length)
    } finally {
        CFRelease(data)
    }
}

private fun sha256LowerHex(bytes: ByteArray): String = memScoped {
    val ctx = alloc<CC_SHA256_CTX>()
    val digest = allocArray<UByteVar>(CC_SHA256_DIGEST_LENGTH)
    CC_SHA256_Init(ctx.ptr)
    if (bytes.isNotEmpty()) {
        bytes.usePinned { pinned ->
            CC_SHA256_Update(ctx.ptr, pinned.addressOf(0), bytes.size.toUInt())
        }
    }
    CC_SHA256_Final(digest, ctx.ptr)
    buildString(CC_SHA256_DIGEST_LENGTH * 2) {
        for (index in 0 until CC_SHA256_DIGEST_LENGTH) {
            val value = digest[index].toInt() and 0xFF
            append(DARWIN_HEX_DIGITS[value ushr 4])
            append(DARWIN_HEX_DIGITS[value and 0x0F])
        }
    }
}

private fun constantTimeEquals(left: String, right: String): Boolean {
    val leftBytes = left.encodeToByteArray()
    val rightBytes = right.encodeToByteArray()
    if (leftBytes.size != rightBytes.size) return false
    var diff = 0
    for (index in leftBytes.indices) {
        diff = diff or (leftBytes[index].toInt() xor rightBytes[index].toInt())
    }
    return diff == 0
}

private fun ByteArray.toData(): NSData = if (isEmpty()) NSData() else usePinned {
    NSData.create(bytes = it.addressOf(0), length = size.toULong())
}
