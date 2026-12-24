package dev.shibasis.reaktor.web.desktop

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.web.DesktopWebView
import dev.shibasis.reaktor.web.NativeWebView
import dev.shibasis.reaktor.web.WebApp
import dev.shibasis.reaktor.web.WebAsset
import dev.shibasis.reaktor.web.WebAssets
import dev.shibasis.reaktor.web.WebContent
import dev.shibasis.reaktor.web.WebProfile
import dev.shibasis.reaktor.web.WebRuntime
import dev.shibasis.reaktor.web.WebSession
import dev.shibasis.reaktor.web.WebViewOptions
import dev.shibasis.reaktor.web.WebViewportConfig
import dev.shibasis.reaktor.web.awaitReady
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.koin.dsl.koinApplication
import java.awt.Color
import java.awt.EventQueue
import java.awt.Point
import java.awt.Robot
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JPanel
import kotlin.math.abs

/** Opt-in desktop probe. A real window and access to its screen pixels are needed for clipping evidence. */
internal suspend fun verifyDesktopViewport() {
    check(NativeWebView.platform == "macos")
    val app = koinApplication {}
    val graph = Graph(dependencyAdapter = KoinDependencyAdapter(app))
    val runtime = graph.Node { WebRuntime(it) }
    val marker = UUID.randomUUID().toString()
    try {
        withPage(runtime, "primary") { view, session ->
            verifySize(view, session, 1440, 900)
            verifySize(view, session, 1920, 1080)
            verifyLargeSnapshot(view, session)
            session.evaluate("localStorage.setItem('probe', '$marker')")
        }
        withPage(runtime, "primary") { _, session ->
            check(session.evaluate("localStorage.getItem('probe')").jsonPrimitive.content == marker)
            session.evaluate("localStorage.removeItem('probe')")
        }
        withPage(runtime, "other") { view, session ->
            check(session.evaluate("localStorage.getItem('probe') === null").jsonPrimitive.boolean)
            println("PASS persistent UUID profile reopens with its data and another profile is isolated")
            verifyClip(view, session)
        }
    } finally {
        try {
            graph.close()
        } finally {
            app.close()
        }
    }
}

private suspend fun withPage(
    runtime: WebRuntime,
    name: String,
    checkPage: suspend (DesktopWebView, WebSession) -> Unit,
) {
    val id = UUID.nameUUIDFromBytes("viewport-probe:$name".toByteArray())
    val options = WebViewOptions(profile = WebProfile.Persistent(id.toString()))
    val html = "<!doctype html><style>html{background:lime}body{margin:0}</style><canvas></canvas>"
    val assets = WebAssets(mapOf("/index.html" to WebAsset(html.encodeToByteArray(), "text/html")))
    val content = WebContent.Bundle(WebApp("viewport", "v1", assets))
    lateinit var frame: JFrame
    lateinit var view: DesktopWebView
    EventQueue.invokeAndWait {
        view = DesktopWebView(runtime, content, options)
        view.setBounds(0, 0, 900, 600)
        frame = JFrame("Web viewport probe").apply {
            isUndecorated = true
            isAlwaysOnTop = true
            contentPane = JPanel(null).apply { add(view) }
            setSize(900, 600)
            setLocationRelativeTo(null)
            isVisible = true
        }
    }
    try {
        withTimeout(20_000) { checkPage(view, view.awaitReady()) }
    } finally {
        try {
            view.close()
            NativeWebView.commands.submit {}.get(10, TimeUnit.SECONDS)
        } finally {
            EventQueue.invokeAndWait { frame.dispose() }
        }
    }
}

private suspend fun verifySize(view: DesktopWebView, session: WebSession, width: Int, height: Int) {
    val zoom = 900f / width
    view.viewport = WebViewportConfig(DpSize(width.dp, height.dp), zoom)
    val script = "[innerWidth, innerHeight, matchMedia('(min-width: 1440px)').matches, " +
        "matchMedia('(min-width: ${width}px)').matches]"
    var viewport = session.evaluate(script).jsonArray
    for (attempt in 1..45) {
        if (viewport[0].jsonPrimitive.int == width && abs(viewport[1].jsonPrimitive.int - height) <= 2) break
        delay(100)
        viewport = session.evaluate(script).jsonArray
    }
    val sized = viewport[0].jsonPrimitive.int == width && abs(viewport[1].jsonPrimitive.int - height) <= 2
    check(sized && viewport[2].jsonPrimitive.boolean && viewport[3].jsonPrimitive.boolean) {
        "Expected $width×$height with matching media queries at $zoom, got $viewport"
    }
    paintNoise(session)
    val bytes = checkNotNull(session.snapshot()) { "Snapshot was unavailable for $viewport" }
    val png = checkNotNull(ImageIO.read(bytes.inputStream()))
    val density = view.graphicsConfiguration.defaultTransform.scaleX
    check(bytes.size in 131_073..16 * 1024 * 1024 && bytes[0] == 0x89.toByte()) { "PNG bytes=${bytes.size}" }
    check(abs(png.width - 900 * density) <= 2 && abs(png.height - height * zoom * density) <= 2) {
        "Unexpected ${png.width}×${png.height} at $density for $viewport"
    }
    println("PASS viewport=$viewport zoom=$zoom PNG=${png.width}×${png.height} bytes=${bytes.size}")
}

/** Exercise the binary snapshot path above the JSON event size limit. */
private suspend fun paintNoise(session: WebSession) {
    session.evaluate(
        """(() => {
            const c = document.querySelector('canvas'), ctx = c.getContext('2d')
            c.width = 1024
            c.height = 384
            const pixels = ctx.createImageData(c.width, c.height)
            const rgba = new Uint32Array(pixels.data.buffer)
            for (let i = 0; i < rgba.length; i++) rgba[i] = 0xff000000 | (Math.random() * 0xffffff)
            ctx.putImageData(pixels, 0, 0)
        })()""",
    )
    delay(250)
}

private suspend fun verifyLargeSnapshot(view: DesktopWebView, session: WebSession) {
    view.viewport = WebViewportConfig(DpSize(1920.dp, 1080.dp), scale = 2f)
    delay(500)
    check(session.evaluate("innerWidth").jsonPrimitive.int == 1920)
    val bytes = checkNotNull(session.snapshot()) { "Missing snapshot at double zoom" }
    val png = checkNotNull(ImageIO.read(bytes.inputStream()))
    check(png.width.toLong() * png.height <= 16L * 1024 * 1024)
    check(png.width >= 1920 && abs(png.height - png.width * 9.0 / 16) <= 2) {
        "Unexpected scaled dimensions ${png.width}×${png.height}"
    }
    println("PASS double zoom snapshot ${png.width}×${png.height}, ${bytes.size} bytes")
}

private suspend fun verifyClip(view: DesktopWebView, session: WebSession) {
    session.evaluate("document.querySelector('canvas').remove()")
    lateinit var origin: Point
    EventQueue.invokeAndWait {
        origin = view.locationOnScreen
        val density = view.graphicsConfiguration.defaultTransform.scaleX.toFloat()
        val stage = Rect(100 * density, 80 * density, 800 * density, 520 * density)
        view.setBounds(-230, -120, 1440, 900)
        view.doLayout()
        view.viewport = WebViewportConfig(DpSize(1440.dp, 900.dp), 1f, stage)
    }
    delay(650)
    check(session.evaluate("innerWidth").jsonPrimitive.int == 1440)
    val robot = Robot()
    fun pixel(x: Int, y: Int): Color = robot.getPixelColor(origin.x + x, origin.y + y)

    // Color-managed displays may map CSS lime into a wider gamut.
    fun green(c: Color) = c.green > 190 && c.green - maxOf(c.red, c.blue) > 80
    val inside = listOf(pixel(102, 82), pixel(450, 300), pixel(798, 518))
    val outside = listOf(pixel(98, 300), pixel(802, 300), pixel(450, 78), pixel(450, 522))
    println("Panned stage pixels inside=$inside outside=$outside")
    check(inside.all(::green)) { "Could not see the clipped page inside its stage" }
    check(outside.none(::green)) { "Page escaped the clip" }
    view.contentVisible = false
    delay(150)
    check(session.evaluate("innerWidth").jsonPrimitive.int == 1440)
    view.contentVisible = true
    println("PASS panned clip on all four edges and stable hidden CSS width")
}
