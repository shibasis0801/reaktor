package dev.shibasis.reaktor.io.connectivity

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * JS [NetworkMonitor] observing browser `navigator.onLine`, `online`/`offline` events, and
 * `navigator.connection` where available, with a safe non-DOM fallback for Cloudflare Workers and
 * Node runtimes.
 */
class WebNetworkMonitor(
    private val scope: dynamic = js("globalThis"),
) : NetworkMonitor {
    private val win: dynamic = readJsProperty(scope, "window")
    private val nav: dynamic = readJsProperty(scope, "navigator")
    private val connection: dynamic = readBrowserConnection(nav)
    private val hasWindowEvents: Boolean = isJsEventTarget(win)
    private val hasConnectionEvents: Boolean = hasWindowEvents && isJsEventTarget(connection)
    private val monitorState = NetworkMonitorState(readBrowserNetworkStatus(hasWindowEvents, nav, connection))

    private val onOnline: (dynamic) -> Unit = {
        val next = if (readConnectionType(connection) == "none") {
            NetworkStatus.Offline
        } else {
            buildBrowserOnlineStatus(connection)
        }
        monitorState.update(next)
    }
    private val onOffline: (dynamic) -> Unit = {
        monitorState.update(NetworkStatus.Offline)
    }
    private val onConnectionChange: (dynamic) -> Unit = {
        monitorState.update(readBrowserNetworkStatus(hasWindowEvents, nav, connection))
    }

    override val status: StateFlow<NetworkStatus> = monitorState.status
    override val reconnectTriggers: Flow<NetworkChange> = monitorState.reconnectTriggers

    init {
        if (hasWindowEvents) {
            ignoreFailure {
                win.addEventListener("online", onOnline)
                win.addEventListener("offline", onOffline)
            }
        }
        if (hasConnectionEvents) {
            ignoreFailure { connection.addEventListener("change", onConnectionChange) }
        }
    }

    override fun close() {
        if (!monitorState.markClosed()) return
        if (hasWindowEvents) {
            ignoreFailure {
                win.removeEventListener("online", onOnline)
                win.removeEventListener("offline", onOffline)
            }
        }
        if (hasConnectionEvents) {
            ignoreFailure { connection.removeEventListener("change", onConnectionChange) }
        }
    }
}

private inline fun ignoreFailure(block: () -> Unit) {
    runCatching(block).getOrNull()
}

private fun readJsProperty(target: dynamic, name: String): dynamic {
    if (target == null || target == undefined) return null
    return runCatching {
        val value = target[name]
        if (value == null || value == undefined) null else value
    }.getOrNull()
}

private fun isJsEventTarget(target: dynamic): Boolean =
    target != null &&
        jsTypeOf(target.addEventListener) == "function" &&
        jsTypeOf(target.removeEventListener) == "function"

private fun readBrowserConnection(nav: dynamic): dynamic =
    readJsProperty(nav, "connection")
        ?: readJsProperty(nav, "mozConnection")
        ?: readJsProperty(nav, "webkitConnection")

private fun readConnectionType(connection: dynamic): String? =
    runCatching { connection?.type as? String }.getOrNull()?.lowercase()

private fun readBrowserNetworkStatus(
    hasWindow: Boolean,
    nav: dynamic,
    connection: dynamic,
): NetworkStatus {
    if (!hasWindow) return NetworkStatus.Unknown
    val navigatorOnline = runCatching { nav?.onLine }.getOrNull()
    if (navigatorOnline == false || readConnectionType(connection) == "none") {
        return NetworkStatus.Offline
    }
    return buildBrowserOnlineStatus(connection)
}

private fun buildBrowserOnlineStatus(connection: dynamic): NetworkStatus.Online {
    val rawType = readConnectionType(connection)
    val transport = when (rawType) {
        "wifi" -> NetworkTransport.Wifi
        "cellular" -> NetworkTransport.Cellular
        "ethernet" -> NetworkTransport.Ethernet
        in OTHER_BROWSER_TYPES -> NetworkTransport.Other
        else -> NetworkTransport.Unknown
    }
    val saveData = runCatching { connection?.saveData == true }.getOrDefault(false)
    val effectiveType = runCatching { connection?.effectiveType as? String }.getOrNull()?.lowercase()
    val constrained = saveData || effectiveType in CONSTRAINED_EFFECTIVE_TYPES
    val metered = transport == NetworkTransport.Cellular || saveData
    return NetworkStatus.Online(
        transport = transport,
        metered = metered,
        constrained = constrained,
        validated = true,
    )
}

private val OTHER_BROWSER_TYPES = setOf("bluetooth", "wimax", "mixed", "other")
private val CONSTRAINED_EFFECTIVE_TYPES = setOf("slow-2g", "2g")
