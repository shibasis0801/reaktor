package dev.shibasis.reaktor.core.lifecycle

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class WebAppLifecycleTest {
    @Test
    fun observesBrowserVisibilityFocusAndPageLifecycleAndCleansUpOnClose() = runTest {
        val harness = createBrowserHarness(visibility = "visible", focused = true)
        val lifecycle = WebAppLifecycle(harness.scope)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertEquals(1, harness.docListenerCount())
        assertEquals(4, harness.winListenerCount())

        harness.setVisibility("hidden")
        harness.emitDoc("visibilitychange")
        runCurrent()
        assertEquals(AppPhase.Background, lifecycle.state.value)
        assertEquals(0, wakeups.size)

        harness.setVisibility("visible")
        harness.emitDoc("visibilitychange")
        harness.emitWin("focus")
        runCurrent()
        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertEquals(1, wakeups.size)

        harness.emitWin("blur")
        assertEquals(AppPhase.Inactive, lifecycle.state.value)
        harness.emitWin("focus")
        runCurrent()
        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertEquals(2, wakeups.size)

        harness.emitWin("pagehide")
        assertEquals(AppPhase.Background, lifecycle.state.value)
        harness.emitWin("pageshow")
        runCurrent()
        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertEquals(3, wakeups.size)

        lifecycle.close()
        lifecycle.close()
        assertEquals(0, harness.docListenerCount())
        assertEquals(0, harness.winListenerCount())

        harness.emitWin("pagehide")
        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        collector.cancel()
    }

    @Test
    fun readsInitialHiddenAndUnfocusedBrowserPhases() {
        val hidden = WebAppLifecycle(createBrowserHarness(visibility = "hidden", focused = false).scope)
        assertEquals(AppPhase.Background, hidden.state.value)
        hidden.close()

        val unfocused = WebAppLifecycle(createBrowserHarness(visibility = "visible", focused = false).scope)
        assertEquals(AppPhase.Inactive, unfocused.state.value)
        unfocused.close()
    }

    @Test
    fun degradesSafelyInWorkerAndNodeNonDomRuntimes() {
        val nodeLike = WebAppLifecycle(js("({})"))
        assertEquals(AppPhase.Foreground, nodeLike.state.value)
        nodeLike.close()

        val workerScope = js(
            """
            ({
                navigator: { userAgent: 'Cloudflare-Workers' },
                addEventListener: function () {
                    throw new Error('Worker global addEventListener must not be called');
                },
                removeEventListener: function () {
                    throw new Error('Worker global removeEventListener must not be called');
                }
            })
            """,
        )
        val workerLifecycle = WebAppLifecycle(workerScope)
        assertEquals(AppPhase.Foreground, workerLifecycle.state.value)
        workerLifecycle.close()
    }

    private fun createBrowserHarness(visibility: String, focused: Boolean): dynamic = js(
        """
        (function (initialVisibility, initialFocused) {
            var docListeners = {};
            var winListeners = {};
            var doc = {
                visibilityState: initialVisibility,
                hidden: initialVisibility === 'hidden',
                hasFocus: function () { return initialFocused; },
                addEventListener: function (type, fn) {
                    (docListeners[type] = docListeners[type] || []).push(fn);
                },
                removeEventListener: function (type, fn) {
                    docListeners[type] = (docListeners[type] || []).filter(function (item) { return item !== fn; });
                }
            };
            var win = {
                addEventListener: function (type, fn) {
                    (winListeners[type] = winListeners[type] || []).push(fn);
                },
                removeEventListener: function (type, fn) {
                    winListeners[type] = (winListeners[type] || []).filter(function (item) { return item !== fn; });
                }
            };
            function countAll(map) {
                var total = 0;
                for (var key in map) total += map[key].length;
                return total;
            }
            return {
                scope: { document: doc, window: win },
                setVisibility: function (next) {
                    doc.visibilityState = next;
                    doc.hidden = next === 'hidden';
                },
                emitDoc: function (type) {
                    (docListeners[type] || []).slice().forEach(function (fn) { fn({}); });
                },
                emitWin: function (type) {
                    (winListeners[type] || []).slice().forEach(function (fn) { fn({}); });
                },
                docListenerCount: function () { return countAll(docListeners); },
                winListenerCount: function () { return countAll(winListeners); }
            };
        })
        """,
    )(visibility, focused)
}
