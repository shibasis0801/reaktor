package dev.shibasis.reaktor.web

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.web.desktop.Snapshots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WebRuntimeTest {
    private open class Host : WebViewHost, WebViewController {
        var created = 0
        var closed = 0
        var loaded: WebContent? = null
        lateinit var context: WebHostContext
        override val features = setOf(WebFeature.Bundles)
        override fun create(): WebViewController = this.also { created++ }
        override fun configure(context: WebHostContext) {
            this.context = context
        }

        override fun load(content: WebContent) {
            loaded = content
        }
        override fun executeJavaScript(script: String) = Unit
        override fun close() {
            closed++
        }
    }

    private fun withRuntime(test: (Graph, WebRuntime) -> Unit) {
        val app = koinApplication {}
        val graph = Graph(dependencyAdapter = KoinDependencyAdapter(app))
        try {
            test(graph, graph.Node { WebRuntime(it) })
        } finally {
            try {
                graph.close()
            } finally {
                app.close()
            }
        }
    }

    @Test fun headlessGraphDoesNotCreateAPlatformViewAndOwnsItsSessions() = withRuntime { graph, runtime ->
        val first = Host()
        val second = Host()
        assertEquals(0, first.created)
        val session = runtime.open(first)
        val other = runtime.open(second)
        val html = WebContent.Html("<p>नमस्ते 🌍</p>")
        session.load(html)
        assertEquals(html, first.loaded)
        assertEquals(html, session.state.value.requestedContent)
        session.close()
        session.close()
        assertEquals(1, first.closed)
        graph.close()
        assertEquals(1, second.closed)
        assertTrue(other.state.value.closed)
        assertFailsWith<IllegalStateException> { runtime.open(Host()) }
        assertFailsWith<IllegalStateException> { session.load(html) }
    }

    @Test
    fun configurationFailureKeepsTheOriginalErrorAndReportsCleanupFailure() = withRuntime { _, runtime ->
        val initial = IllegalArgumentException("Invalid options")
        val cleanup = IllegalStateException("Release failed")
        val host = object : Host() {
            override fun configure(context: WebHostContext): Unit = throw initial
            override fun close() {
                super.close()
                throw cleanup
            }
        }
        val failure = assertFailsWith<IllegalArgumentException> { runtime.open(host) }
        assertSame(initial, failure)
        assertSame(cleanup, failure.suppressedExceptions.single())
        assertEquals(1, host.closed)
    }

    @Test
    fun unsupportedOrClosedCaptureIsEmpty() = withRuntime { _, runtime ->
        val session = runtime.open(Host())
        runBlocking {
            assertNull(session.snapshot())
            session.close()
            assertNull(session.snapshot())
        }
    }

    @Test
    fun captureBelongsToOneDocumentAndPropagatesCancellation() = withRuntime { _, runtime ->
        val started = CompletableDeferred<Unit>()
        val bytes = CompletableDeferred<ByteArray>()
        val host = object : Host() {
            override suspend fun snapshot(): ByteArray {
                started.complete(Unit)
                return bytes.await()
            }
        }
        val session = runtime.open(host)
        runBlocking {
            val stale = async { session.snapshot() }
            started.await()
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { session.snapshot() }
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
            host.context.navigationStarted("about:blank")
            val current = byteArrayOf(1, 2, 3)
            bytes.complete(current)
            assertNull(stale.await())
            assertSame(current, session.snapshot())
        }
    }

    @Test
    fun discardedCaptureCannotCompleteTheNextRequest() = runBlocking {
        val snapshots = Snapshots()
        var firstId = 0L
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            snapshots.capture { firstId = it }
        }
        val nextId = CompletableDeferred<Long>()
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            snapshots.capture { nextId.complete(it) }
        }
        assertFalse(nextId.isCompleted)
        snapshots.discard()
        assertNull(first.await())
        val id = withTimeout(1_000) { nextId.await() }
        assertTrue(id > firstId)
        snapshots.receive(firstId, byteArrayOf(1))
        assertFalse(next.isCompleted)
        val current = byteArrayOf(2)
        snapshots.receive(id, current)
        assertSame(current, withTimeout(1_000) { next.await() })
    }

    @Test
    fun cancelledOrFailedCaptureReleasesItsPermit() = runBlocking {
        val snapshots = Snapshots()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { snapshots.capture {} }
        cancelled.cancelAndJoin()
        withTimeout(1_000) {
            assertFailsWith<IllegalStateException> { snapshots.capture { error("No native view") } }
            assertNull(snapshots.capture { snapshots.receive(it, null) })
        }
    }

    @Test
    fun zoomAcceptsTheWholeViewportRangeAndRejectsNonFiniteFactors() = withRuntime { _, runtime ->
        val factors = mutableListOf<Double>()
        val host = object : Host() {
            override val features = setOf(WebFeature.Zoom)
            override fun zoom(factor: Double) {
                factors += factor
            }
        }
        val session = runtime.open(host)
        for (factor in listOf(0.1, 0.125, 5.0)) session.zoom(factor)
        for (factor in listOf(0.099, 5.01, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { session.zoom(factor) }
        }
        assertEquals(listOf(0.1, 0.125, 5.0), factors)
    }

    @Test fun detachingRuntimeReleasesViews() = withRuntime { graph, runtime ->
        val host = Host()
        runtime.open(host)
        graph.detach(runtime)
        assertEquals(1, host.closed)
        assertFailsWith<IllegalStateException> { runtime.open(host) }
    }

    @Test fun graphClosingDuringNativeCreationReleasesTheUnregisteredView() = withRuntime { graph, runtime ->
        val host = Host()
        assertFailsWith<IllegalStateException> {
            runtime.open(object : WebViewHost {
                override fun create(): WebViewController {
                    graph.close()
                    return host
                }
            })
        }
        assertEquals(1, host.closed)
    }

    @Test fun oneFailedReleaseDoesNotLeakOtherViews() = withRuntime { _, runtime ->
        val host = Host()
        runtime.open(object : WebViewHost {
            override fun create(): WebViewController = object : WebViewController {
                override fun load(content: WebContent) = Unit
                override fun executeJavaScript(script: String) = Unit
                override fun close(): Unit = error("release failed")
            }
        })
        runtime.open(host)
        assertFailsWith<IllegalStateException> { runtime.close() }
        assertEquals(1, host.closed)
        runtime.close()
    }

    @Test fun unsafeUrlSchemesAndNullTerminatedPayloadsAreRejected() {
        listOf("file:///etc/passwd", "javascript:alert(1)", "https://example.com\u0000other").forEach {
            assertFailsWith<IllegalArgumentException> { WebContent.Url(it) }
        }
        assertFailsWith<IllegalArgumentException> { WebContent.Html("\u0000") }
    }

    @Test fun documentNavigationStaysWithinTheRequestedBundleRevision() = withRuntime { _, runtime ->
        val host = Host()
        val session = runtime.open(host)
        session.load(WebContent.Html("<p>Inline document</p>"))
        assertTrue(host.context.allowsNavigation("about:blank#section"))
        assertTrue(!host.context.allowsNavigation("about:blank/other"))
        val html = WebAsset("<p>App</p>".encodeToByteArray(), "text/html")
        val app = WebApp("probe", "v1", WebAssets(mapOf("/index.html" to html)))
        session.load(WebContent.Bundle(app))
        assertTrue(host.context.allowsNavigation(app.origin + "/v1/index.html"))
        assertTrue(!host.context.allowsNavigation(app.origin + "/v2/index.html"))
        assertTrue(!host.context.allowsNavigation("about:blank"))
    }
}
