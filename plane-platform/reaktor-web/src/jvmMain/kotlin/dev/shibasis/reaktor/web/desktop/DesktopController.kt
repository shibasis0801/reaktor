package dev.shibasis.reaktor.web.desktop

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.web.NativeWebCallbacks
import dev.shibasis.reaktor.web.NativeWebView
import dev.shibasis.reaktor.web.WebApp
import dev.shibasis.reaktor.web.WebContent
import dev.shibasis.reaktor.web.WebDownload
import dev.shibasis.reaktor.web.WebFeature
import dev.shibasis.reaktor.web.WebHostContext
import dev.shibasis.reaktor.web.WebViewController
import dev.shibasis.reaktor.web.WebViewOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.awt.Canvas
import java.awt.EventQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private enum class EventKind(val wireName: String) {
    Start("start"),
    Commit("commit"),
    Finish("finish"),
    Terminated("terminated"),
    Message("message"),
    Download("download"),
    Evaluation("evaluation"),
}

private val eventKinds = EventKind.entries.associateBy { it.wireName }

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.content.orEmpty()

private fun JsonObject.flag(key: String) = text(key) == "true"

internal class DesktopController(
    canvas: Canvas,
    options: WebViewOptions,
    private val onAttached: () -> Unit,
    private val onFailure: (Throwable) -> Unit,
) : WebViewController, NativeWebCallbacks {
    private var handle = 0L
    private var failed = false
    private val snapshots = Snapshots()
    private val evaluations = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()

    @Volatile
    private var closed = false

    @Volatile
    private var app: WebApp? = null

    @Volatile
    private lateinit var context: WebHostContext

    override val features: Set<WebFeature>
        get() {
            val mask = NativeWebView.features()
            return WebFeature.entries.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
        }

    init {
        check(EventQueue.isDispatchThread()) { "Create the desktop host on the AWT event thread" }
        check(canvas.isDisplayable) { "The AWT host must be displayable" }
        NativeWebView.ensureLoaded()
        submit {
            handle = NativeWebView.open(canvas, options, this)
            EventQueue.invokeLater { if (!closed) onAttached() }
        }
    }

    override fun configure(context: WebHostContext) {
        this.context = context
    }

    override fun allowsNavigation(url: String): Boolean =
        !closed && ::context.isInitialized && context.allowsNavigation(canonical(url))

    override fun event(body: String) {
        if (closed) return
        runCatchingCancellable {
            dispatch(Json.parseToJsonElement(body).jsonObject)
        }.onFailure { error ->
            // Callbacks run on the native UI thread. Destruction belongs to the command queue.
            NativeWebView.commands.execute { if (!closed && !failed) fail(error) }
        }
    }

    private fun dispatch(event: JsonObject) {
        fun url() = canonical(event.text("url"))
        when (eventKinds[event.text("kind")] ?: return) {
            EventKind.Start -> {
                discardRequests()
                context.navigationStarted(url())
            }

            EventKind.Commit -> context.navigationCommitted(
                url(),
                event.text("title"),
                event.flag("back"),
                event.flag("forward"),
            )

            EventKind.Finish -> context.navigationFinished(event.text("error").ifEmpty { null })

            EventKind.Terminated -> context.rendererTerminated()

            EventKind.Message -> context.message(event.text("body"), url(), event.flag("main"))

            EventKind.Download -> context.download(WebDownload(url(), event.text("name"), event.text("mime")))

            EventKind.Evaluation -> completeEvaluation(
                event.text("id"),
                event.text("error"),
                event["value"] ?: JsonNull,
            )
        }
    }

    private fun completeEvaluation(id: String, error: String, value: JsonElement) {
        val result = evaluations.remove(id) ?: return
        if (error.isEmpty()) result.complete(value) else result.completeExceptionally(IllegalStateException(error))
    }

    private fun canonical(url: String): String {
        val bundle = app ?: return url
        val prefix = "reaktor-app://${bundle.id}/${bundle.revision}/"
        if (!url.startsWith(prefix)) return url
        return "${bundle.origin}/${bundle.revision}/${url.removePrefix(prefix)}"
    }

    override fun load(content: WebContent) {
        app = (content as? WebContent.Bundle)?.app
        submit {
            NativeWebView.clearAssets(handle)
            when (content) {
                is WebContent.Url -> NativeWebView.load(handle, false, content.url)
                is WebContent.Html -> NativeWebView.load(handle, true, content.html)
                is WebContent.Bundle -> loadBundle(content.app)
            }
        }
    }

    private fun loadBundle(bundle: WebApp) {
        var size = 0L
        bundle.assets.paths.forEach { path ->
            val asset = requireNotNull(bundle.assets.read(path)) { "Missing bundle asset $path" }
            size += asset.bytes.size
            require(size <= 64 * 1024 * 1024) { "Bundle exceeds 64 MiB" }
            NativeWebView.asset(handle, path, asset.mimeType, asset.bytes, bundle.contentSecurityPolicy)
        }
        NativeWebView.load(handle, false, "reaktor-app://${bundle.id}/${bundle.revision}${bundle.entrypoint}")
    }

    override fun executeJavaScript(script: String) = submit { NativeWebView.execute(handle, script) }

    override suspend fun evaluate(script: String): JsonElement {
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<JsonElement>()
        evaluations[id] = result
        try {
            submit { NativeWebView.evaluate(handle, id, script) }
            return result.await()
        } finally {
            evaluations.remove(id)
        }
    }

    override suspend fun snapshot(): ByteArray? = snapshots.capture { id ->
        NativeWebView.commands.execute {
            val available = !closed && !failed && handle != 0L
            if (!available || !NativeWebView.snapshot(handle, id)) snapshots.receive(id, null)
        }
    }

    override fun snapshot(requestId: Long, png: ByteArray?) = snapshots.receive(requestId, png)

    override fun reload() = submit { NativeWebView.control(handle, 0, 0.0) }

    override fun back() = submit { NativeWebView.control(handle, 1, 0.0) }

    override fun forward() = submit { NativeWebView.control(handle, 2, 0.0) }

    override fun zoom(factor: Double) = submit { NativeWebView.control(handle, 3, factor) }

    override fun openDevTools() = submit { NativeWebView.control(handle, 4, 0.0) }

    fun bounds(bounds: DesktopBounds, visible: Boolean) {
        if (!closed) submit { NativeWebView.bounds(handle, bounds.nativeCoordinates(), bounds.zoom, visible) }
    }

    override fun focus() {
        if (!closed) submit { NativeWebView.focus(handle) }
    }

    private fun submit(action: () -> Unit) {
        check(!closed) { "WebView is closed" }
        NativeWebView.commands.execute {
            if (closed || failed) return@execute
            runCatchingCancellable { action() }.onFailure(::fail)
        }
    }

    private fun discardRequests(error: Throwable? = null) {
        snapshots.discard()
        evaluations.forEach { (id, result) ->
            if (evaluations.remove(id, result)) {
                if (error == null) result.cancel() else result.completeExceptionally(error)
            }
        }
    }

    private fun fail(error: Throwable) {
        failed = true
        discardRequests(error)
        release()
        EventQueue.invokeLater { if (!closed) onFailure(error) }
    }

    private fun release() {
        if (handle == 0L) return
        NativeWebView.destroy(handle)
        NativeWebView.handles -= handle
        handle = 0L
    }

    override fun close() {
        closed = true
        discardRequests()
        NativeWebView.commands.execute { release() }
    }
}
