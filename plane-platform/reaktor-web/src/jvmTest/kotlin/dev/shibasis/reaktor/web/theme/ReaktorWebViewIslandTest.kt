package dev.shibasis.reaktor.web.theme

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.surface.SurfaceSchema
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey
import dev.shibasis.reaktor.surface.compose.SurfaceHost
import dev.shibasis.reaktor.surface.compose.rememberLease
import dev.shibasis.reaktor.web.LocalWebSafeAreaInsets
import dev.shibasis.reaktor.web.ReaktorWebViewIsland
import dev.shibasis.reaktor.web.WebContent
import dev.shibasis.reaktor.web.WebFeature
import dev.shibasis.reaktor.web.WebHostContext
import dev.shibasis.reaktor.web.WebRuntime
import dev.shibasis.reaktor.web.WebViewController
import dev.shibasis.reaktor.web.WebViewHost
import dev.shibasis.reaktor.web.WebViewIslandConfig
import dev.shibasis.reaktor.web.WebViewState
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReaktorWebViewIslandTest {
    private val darkTheme = object : ThemeSnapshot {
        override val id = "test/dark"
        override val schema = SurfaceSchema.Dark
    }

    private val lightTheme = object : ThemeSnapshot {
        override val id = "test/light"
        override val schema = SurfaceSchema.Light
    }

    private class RecordingHost : WebViewHost {
        val controllers = mutableListOf<RecordingController>()
        val created: Int get() = controllers.size
        val closed: Int get() = controllers.count { it.closed }

        override fun create(): WebViewController = RecordingController().also { controllers += it }
    }

    private class RecordingController : WebViewController {
        lateinit var context: WebHostContext
        val scripts = mutableListOf<String>()
        var reloads = 0
        var backs = 0
        var closed = false
        override val features = setOf(WebFeature.Evaluation, WebFeature.Navigation, WebFeature.History)

        override fun configure(context: WebHostContext) { this.context = context }
        override fun load(content: WebContent) = Unit
        override fun executeJavaScript(script: String) { scripts += script }
        override fun reload() { reloads++ }
        override fun back() { backs++ }
        override fun close() { closed = true }
    }

    private fun withRuntime(block: (WebRuntime) -> Unit) {
        val app = koinApplication {}
        val graph = Graph(dependencyAdapter = KoinDependencyAdapter(app))
        try {
            block(graph.Node(::WebRuntime))
        } finally {
            graph.close()
            app.close()
        }
    }

    @Test
    fun islandExposesIdentityActionsEscapeHatchAndLeasedSessionTeardown() = withRuntime { runtime ->
        val host = RecordingHost()
        val state = WebViewState()
        var epoch by mutableLongStateOf(1L)
        var mounted by mutableStateOf(true)
        val config = WebViewIslandConfig(id = "preview-web", label = "Preview browser")

        runComposeUiTest {
            setContent {
                SurfaceHost(snapshot = darkTheme) {
                    Column {
                        if (mounted) {
                            ReaktorWebViewIsland(
                                modifier = Modifier.size(320.dp, 200.dp).testTag("web-island"),
                                state = state,
                                visible = true,
                                epoch = epoch,
                                island = config,
                            ) {
                                val activeEpoch = LocalIslandEpoch.current
                                key(runtime, state) {
                                    rememberLease(activeEpoch) {
                                        val session = runtime.open(host)
                                        state.attach(session)
                                        AutoCloseable {
                                            session.close()
                                            state.detach(session)
                                        }
                                    }
                                }
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .testTag("web-surface")
                                        .onKeyEvent { it.type == KeyEventType.KeyDown && it.key == Key.Tab }
                                        .focusable(),
                                )
                            }
                        }
                        Box(Modifier.size(20.dp).testTag("after").focusable())
                    }
                }
            }
            waitForIdle()
            assertEquals(1, host.created)
            assertEquals(0, host.closed)
            assertNotNull(state.session.value)

            val islandNode = onNodeWithTag("web-island").fetchSemanticsNode()
            assertEquals("preview-web", islandNode.config.getOrNull(ReaktorElementIdKey))
            assertEquals(listOf("Preview browser"), islandNode.config.getOrNull(SemanticsProperties.ContentDescription))
            assertEquals(listOf("Reload"), islandNode.config[SemanticsActions.CustomActions].map { it.label })

            host.controllers.last().context.navigationCommitted("https://example.test", "Example", back = true, forward = false)
            waitForIdle()
            onNodeWithTag("web-island").performCustomAccessibilityActionWithLabel("Reload")
            onNodeWithTag("web-island").performCustomAccessibilityActionWithLabel("Back")
            assertEquals(1, host.controllers.last().reloads)
            assertEquals(1, host.controllers.last().backs)

            onNodeWithTag("web-surface").requestFocus()
            onNodeWithTag("web-surface").assertIsFocused()
            onRoot().performKeyInput { pressKey(Key.Escape) }
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithTag("after").assertIsFocused()

            epoch = 2L
            waitForIdle()
            assertEquals(2, host.created)
            assertEquals(1, host.closed)
            assertNotNull(state.session.value, "Previous lease close must not detach the new epoch's session")

            mounted = false
            waitForIdle()
            assertEquals(2, host.closed)
            assertNull(state.session.value)
        }
    }

    @Test
    fun injectsThemeAndSafeAreaCssReactivelyOnCommitThemeSwitchAndNavigation() = withRuntime { runtime ->
        val host = RecordingHost()
        val state = WebViewState()
        var theme by mutableStateOf<ThemeSnapshot>(darkTheme)
        var insets by mutableStateOf(WebSafeAreaInsets(top = 44f, bottom = 34f))

        runComposeUiTest {
            setContent {
                SurfaceHost(snapshot = theme) {
                    CompositionLocalProvider(LocalWebSafeAreaInsets provides insets) {
                        ReaktorWebViewIsland(
                            modifier = Modifier.size(320.dp, 200.dp),
                            state = state,
                            visible = true,
                            epoch = 1L,
                            island = WebViewIslandConfig(),
                        ) {
                            val activeEpoch = LocalIslandEpoch.current
                            key(runtime, state) {
                                rememberLease(activeEpoch) {
                                    val session = runtime.open(host)
                                    state.attach(session)
                                    AutoCloseable {
                                        session.close()
                                        state.detach(session)
                                    }
                                }
                            }
                            Box(Modifier.fillMaxSize())
                        }
                    }
                }
            }
            waitForIdle()
            val controller = host.controllers.single()
            assertTrue(controller.scripts.isEmpty(), "Must wait for a committed document before injecting CSS")

            controller.context.navigationStarted("https://example.test/one")
            controller.context.navigationCommitted("https://example.test/one", "One", back = false, forward = false)
            controller.context.navigationFinished()
            waitForIdle()
            assertEquals(buildWebThemeInjectionScript(darkTheme, insets), controller.scripts.last())

            val countBeforeSwitch = controller.scripts.size
            theme = lightTheme
            insets = WebSafeAreaInsets(top = 20f, bottom = 0f, left = 12f, right = 12f)
            waitForIdle()
            assertEquals(countBeforeSwitch + 1, controller.scripts.size)
            assertEquals(buildWebThemeInjectionScript(lightTheme, insets), controller.scripts.last())

            val countBeforeNavigation = controller.scripts.size
            controller.context.navigationStarted("https://example.test/two")
            controller.context.navigationCommitted("https://example.test/two", "Two", back = true, forward = false)
            waitForIdle()
            assertTrue(controller.scripts.size > countBeforeNavigation)
            assertEquals(buildWebThemeInjectionScript(lightTheme, insets), controller.scripts.last())
        }
    }
}
