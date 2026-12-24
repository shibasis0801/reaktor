package dev.shibasis.reaktor.web

import java.awt.Canvas
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal interface NativeWebCallbacks {
    fun event(body: String)
    fun snapshot(requestId: Long, png: ByteArray?) = Unit
    fun allowsNavigation(url: String): Boolean
}

internal object NativeWebView {
    private var loaded = false
    val platform: String = when {
        System.getProperty("os.name").startsWith("Mac") -> "macos"
        System.getProperty("os.name").startsWith("Windows") -> "windows"
        else -> "linux"
    }
    private val jawtPath: String
        get() {
            val home = System.getProperty("java.home")
            return when (platform) {
                "macos" -> "$home/lib/libjawt.dylib"
                "windows" -> "$home/bin/jawt.dll"
                else -> "$home/lib/libjawt.so"
            }
        }

    lateinit var directory: String
        private set

    val handles = ConcurrentHashMap.newKeySet<Long>()

    // AppKit accessibility can wait on the EDT. The EDT must never wait on AppKit.
    val commands = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "reaktor-webview-commands").apply { isDaemon = true }
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val architecture = when (System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "arm64"
            "x86_64", "amd64" -> "x64"
            else -> error("Unsupported desktop architecture")
        }
        val folder = Files.createTempDirectory("reaktor-webview-").toFile().apply { deleteOnExit() }
        directory = folder.absolutePath
        val root = "/native/$platform-$architecture/"
        val filename = System.mapLibraryName("ReaktorWebView")
        val library = checkNotNull(extract(folder, root + filename)) {
            "Missing $root$filename. Build :reaktor-web:desktopWebViewNative on the matching host"
        }
        extract(folder, root + "libReaktorWebExtension.so")
        extract(folder, root + "WebView2Loader.dll")?.let { System.load(it.absolutePath) }
        System.load(library.absolutePath)
        check(abiVersion() == 3) { "Unsupported Reaktor WebView native ABI" }
        loaded = true
        Runtime.getRuntime().addShutdownHook(Thread({ shutdown() }, "reaktor-webview-shutdown"))
    }

    fun open(canvas: Canvas, options: WebViewOptions, callbacks: NativeWebCallbacks): Long {
        val profile = when (val requested = options.profile) {
            WebProfile.Browser -> throw WebUnavailable(
                WebFeature.BrowserStorage,
                "Browser storage is only available in iframe hosts",
            )

            WebProfile.Ephemeral -> "ephemeral"

            is WebProfile.Persistent -> requested.id
        }
        val handle = create(canvas, options.debug, jawtPath, profile, directory, callbacks)
        check(handle != 0L) { "Native WebView creation failed" }
        handles += handle
        return handle
    }

    external fun abiVersion(): Int
    external fun features(): Int
    external fun create(
        canvas: Canvas,
        debug: Boolean,
        jawtPath: String,
        profile: String,
        nativeDirectory: String,
        callbacks: NativeWebCallbacks,
    ): Long
    external fun bounds(handle: Long, coordinates: DoubleArray, zoom: Double, visible: Boolean)
    external fun load(handle: Long, html: Boolean, value: String)
    external fun execute(handle: Long, script: String)
    external fun evaluate(handle: Long, id: String, script: String)
    external fun snapshot(handle: Long, requestId: Long): Boolean
    external fun control(handle: Long, action: Int, value: Double)
    external fun clearAssets(handle: Long)
    external fun asset(handle: Long, path: String, mime: String, bytes: ByteArray, csp: String)
    external fun focus(handle: Long)
    external fun destroy(handle: Long)
}

private fun extract(folder: File, resource: String): File? {
    val stream = NativeWebView::class.java.getResourceAsStream(resource) ?: return null
    return stream.use { input ->
        val file = folder.resolve(resource.substringAfterLast('/'))
        file.deleteOnExit()
        file.outputStream().use { output -> input.copyTo(output) }
        file
    }
}

private fun NativeWebView.shutdown() {
    runCatching {
        commands.submit { handles.toList().forEach(::destroy) }.get(10, TimeUnit.SECONDS)
    }.onFailure { System.err.println("WebView shutdown failed: ${it.message}") }
}
