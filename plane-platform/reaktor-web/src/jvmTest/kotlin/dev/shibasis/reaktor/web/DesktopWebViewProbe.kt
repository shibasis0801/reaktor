package dev.shibasis.reaktor.web

import dev.shibasis.reaktor.core.build.Entry
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.web.desktop.verifyDesktopViewport
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.koin.dsl.koinApplication
import java.awt.BorderLayout
import java.awt.EventQueue
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JPanel

@Entry
fun main(args: Array<String>) {
    if ("--viewport" in args) {
        runBlocking { verifyDesktopViewport() }
    } else {
        EventQueue.invokeLater { openInteractiveProbe() }
    }
}

private fun openInteractiveProbe() {
    val app = koinApplication {}
    val graph = Graph(dependencyAdapter = KoinDependencyAdapter(app))
    val runtime = graph.Node { WebRuntime(it) }
    val bridge = graph.Node { probeBridge(it) }
    val view = DesktopWebView(runtime, probeContent(), WebViewOptions(debug = true), bridge)
    val frame = JFrame("Reaktor WebView embedding probe")
    frame.add(probeControls(view), BorderLayout.NORTH)
    frame.add(view, BorderLayout.CENTER)
    frame.setSize(900, 580)
    frame.setLocationByPlatform(true)
    frame.defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
    frame.addWindowListener(object : WindowAdapter() {
        override fun windowClosed(event: WindowEvent) {
            try {
                view.close()
                graph.close()
            } finally {
                app.close()
            }
        }
    })
    frame.isVisible = true
    runtime.coroutineScope.launch {
        runCatchingCancellable { verifyBridge(view) }.exceptionOrNull()?.let { error ->
            error.printStackTrace()
            if (view.failure != null) EventQueue.invokeLater { frame.dispose() }
        }
    }
}

private fun probeControls(view: DesktopWebView) = JPanel().apply {
    add(JButton("Focus").apply { addActionListener { view.focusWebView() } })
    val execute = JButton("Execute JS")
    execute.addActionListener {
        val script = "document.getElementById('status').textContent='Host JavaScript executed ✓'"
        view.session?.executeJavaScript(script)
    }
    add(execute)
    add(JButton("Hide / show").apply { addActionListener { view.isVisible = !view.isVisible } })
}

internal suspend fun DesktopWebView.awaitReady(): WebSession {
    while (!nativeAttached || session?.state?.value?.loading != false) {
        failure?.let { throw it }
        delay(50)
    }
    val active = requireNotNull(session)
    check(active.state.value.error == null) { active.state.value.toString() }
    return active
}

private suspend fun verifyBridge(view: DesktopWebView) {
    val session = checkNotNull(withTimeoutOrNull(15_000) { view.awaitReady() }) { "WebView did not attach and load" }
    val result = withTimeoutOrNull(10_000) {
        var text = ""
        while (!text.startsWith("Typed bridge received:")) {
            delay(50)
            text = session.evaluate("document.getElementById('bridge').textContent").jsonPrimitive.content
        }
        text
    }
    check(result == "Typed bridge received: नमस्ते 🌍") {
        "Unexpected response: $result, state=${session.state.value}"
    }
    println("WebView bundle/typed bridge/evaluation PASS: $result")
}
