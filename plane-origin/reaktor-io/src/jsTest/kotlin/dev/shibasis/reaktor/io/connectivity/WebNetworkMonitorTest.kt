package dev.shibasis.reaktor.io.connectivity

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class WebNetworkMonitorTest {
    @Test
    fun observesConnectionHandoffAndOnlineOfflineTransitions() = runTest {
        val harness = createBrowserNetworkHarness(online = true, type = "wifi", saveData = false)
        val monitor = WebNetworkMonitor(harness.scope)
        val changes = mutableListOf<NetworkChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            monitor.reconnectTriggers.collect { changes += it }
        }

        assertEquals(NetworkStatus.Online(NetworkTransport.Wifi), monitor.status.value)
        assertEquals(2, harness.winListenerCount())
        assertEquals(1, harness.connListenerCount())

        harness.setConnection("cellular", true, "4g")
        harness.emitConn("change")
        val expectedCellular = NetworkStatus.Online(
            transport = NetworkTransport.Cellular,
            metered = true,
            constrained = true,
            validated = true,
        )
        assertEquals(expectedCellular, monitor.status.value)

        harness.setOnline(false)
        harness.emitWin("offline")
        assertEquals(NetworkStatus.Offline, monitor.status.value)

        harness.setOnline(true)
        harness.emitWin("online")
        runCurrent()
        assertEquals(expectedCellular, monitor.status.value)
        assertEquals(
            listOf(
                NetworkChange.TransportChanged(NetworkTransport.Wifi, NetworkTransport.Cellular),
                NetworkChange.Lost,
                NetworkChange.Regained(expectedCellular),
            ),
            changes,
        )

        monitor.close()
        collector.cancel()
    }

    @Test
    fun removesAllBrowserListenersOnCloseAndIgnoresLateEvents() {
        val harness = createBrowserNetworkHarness(online = true, type = "wifi", saveData = false)
        val monitor = WebNetworkMonitor(harness.scope)
        assertEquals(2, harness.winListenerCount())
        assertEquals(1, harness.connListenerCount())

        monitor.close()
        monitor.close()
        assertEquals(0, harness.winListenerCount())
        assertEquals(0, harness.connListenerCount())

        harness.emitWin("offline")
        assertEquals(NetworkStatus.Online(NetworkTransport.Wifi), monitor.status.value)
    }

    @Test
    fun handlesBrowsersWithoutNavigatorConnectionApi() {
        val harness = createSimpleBrowserHarness(online = false)
        val monitor = WebNetworkMonitor(harness.scope)
        assertEquals(NetworkStatus.Offline, monitor.status.value)

        harness.setOnline(true)
        harness.emitWin("online")
        assertEquals(NetworkStatus.Online(NetworkTransport.Unknown), monitor.status.value)
        monitor.close()
    }

    @Test
    fun degradesSafelyInWorkerAndNodeNonDomRuntimes() {
        val nodeLike = WebNetworkMonitor(js("({})"))
        assertEquals(NetworkStatus.Unknown, nodeLike.status.value)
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
        val workerMonitor = WebNetworkMonitor(workerScope)
        assertEquals(NetworkStatus.Unknown, workerMonitor.status.value)
        workerMonitor.close()
    }

    private fun createBrowserNetworkHarness(online: Boolean, type: String, saveData: Boolean): dynamic = js(
        """
        (function (initialOnline, initialType, initialSaveData) {
            var winListeners = {};
            var connListeners = {};
            var connection = {
                type: initialType,
                saveData: initialSaveData,
                effectiveType: '4g',
                addEventListener: function (ev, fn) {
                    (connListeners[ev] = connListeners[ev] || []).push(fn);
                },
                removeEventListener: function (ev, fn) {
                    connListeners[ev] = (connListeners[ev] || []).filter(function (item) { return item !== fn; });
                }
            };
            var nav = { onLine: initialOnline, connection: connection };
            var win = {
                addEventListener: function (ev, fn) {
                    (winListeners[ev] = winListeners[ev] || []).push(fn);
                },
                removeEventListener: function (ev, fn) {
                    winListeners[ev] = (winListeners[ev] || []).filter(function (item) { return item !== fn; });
                }
            };
            function countAll(map) {
                var total = 0;
                for (var key in map) total += map[key].length;
                return total;
            }
            return {
                scope: { window: win, navigator: nav },
                setOnline: function (next) { nav.onLine = next; },
                setConnection: function (nextType, nextSaveData, nextEffectiveType) {
                    connection.type = nextType;
                    connection.saveData = nextSaveData;
                    connection.effectiveType = nextEffectiveType;
                },
                emitWin: function (ev) {
                    (winListeners[ev] || []).slice().forEach(function (fn) { fn({}); });
                },
                emitConn: function (ev) {
                    (connListeners[ev] || []).slice().forEach(function (fn) { fn({}); });
                },
                winListenerCount: function () { return countAll(winListeners); },
                connListenerCount: function () { return countAll(connListeners); }
            };
        })
        """,
    )(online, type, saveData)

    private fun createSimpleBrowserHarness(online: Boolean): dynamic = js(
        """
        (function (initialOnline) {
            var winListeners = {};
            var nav = { onLine: initialOnline };
            var win = {
                addEventListener: function (ev, fn) {
                    (winListeners[ev] = winListeners[ev] || []).push(fn);
                },
                removeEventListener: function (ev, fn) {
                    winListeners[ev] = (winListeners[ev] || []).filter(function (item) { return item !== fn; });
                }
            };
            return {
                scope: { window: win, navigator: nav },
                setOnline: function (next) { nav.onLine = next; },
                emitWin: function (ev) {
                    (winListeners[ev] || []).slice().forEach(function (fn) { fn({}); });
                }
            };
        })
        """,
    )(online)
}
