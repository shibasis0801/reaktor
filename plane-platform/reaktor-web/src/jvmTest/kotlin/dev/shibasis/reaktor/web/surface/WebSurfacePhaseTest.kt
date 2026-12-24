package dev.shibasis.reaktor.web.surface

import dev.shibasis.reaktor.web.WebContent
import dev.shibasis.reaktor.web.WebSessionState
import dev.shibasis.reaktor.web.WebViewState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebSurfacePhaseTest {
    private val requested = WebContent.Url("https://example.test/board")
    private val first = WebSessionState(requestedContent = requested, loading = true)
    private val ready = first.copy(committedUrl = "https://example.test/board", loading = false)

    @Test
    fun aPageIsReadyOnlyWhenItIsCommittedAndFinished() {
        assertEquals(WebSurfacePhase.Starting, webSurfacePhase(null, null, presented = false))
        assertEquals(WebSurfacePhase.Loading, webSurfacePhase(WebSessionState(), null, presented = false))
        assertEquals(WebSurfacePhase.Loading, webSurfacePhase(first, null, presented = false))
        assertEquals(WebSurfacePhase.Loading, webSurfacePhase(first.copy(committedUrl = "about:blank"), null, presented = false))
        assertEquals(WebSurfacePhase.Ready, webSurfacePhase(ready, null, presented = false))
        assertEquals(WebSurfacePhase.Ready, webSurfacePhase(ready, null, presented = true))
        assertEquals(WebSurfacePhase.Loading, webSurfacePhase(ready.copy(closed = true), null, presented = false))
    }

    @Test
    fun aShownPageStaysUpThroughALaterNavigationAndAFailedRefresh() {
        assertEquals(WebSurfacePhase.Refreshing, webSurfacePhase(ready.copy(loading = true), null, presented = true))
        assertEquals(WebSurfacePhase.Stale("Refresh unavailable"),
            webSurfacePhase(ready.copy(error = "Refresh unavailable"), null, presented = true))
        assertTrue(WebSurfacePhase.Stale("Refresh unavailable").showsPage)
        assertTrue(WebSurfacePhase.Refreshing.showsPage)
        assertTrue(WebSurfacePhase.Ready.showsPage)
    }

    @Test
    fun aPageThatNeverLoadedFailsWithWhatTheViewReported() {
        assertEquals(WebSurfacePhase.Failed("Page unavailable"),
            webSurfacePhase(first.copy(loading = false, error = "Page unavailable"), null, presented = false))
        assertEquals(WebSurfacePhase.Failed("renderer gone"), webSurfacePhase(ready, IllegalStateException("renderer gone"), presented = true))
        assertEquals(WebSurfacePhase.Failed("IllegalStateException"), webSurfacePhase(null, IllegalStateException(" "), presented = false))
        listOf(WebSurfacePhase.Starting, WebSurfacePhase.Loading, WebSurfacePhase.Failed("x")).forEach {
            assertFalse(it.showsPage, "$it keeps the native view off screen")
        }
    }

    @Test
    fun aHostCanHoldThePageOffScreenWithoutLosingItsPhase() {
        val state = WebViewState()
        assertEquals(WebSurfacePhase.Starting, state.phase.value)
        assertFalse(state.held.value)
        state.hold(true)
        assertTrue(state.held.value)
        assertEquals(WebSurfacePhase.Starting, state.phase.value)
        state.hold(false)
        assertFalse(state.held.value)
    }
}
