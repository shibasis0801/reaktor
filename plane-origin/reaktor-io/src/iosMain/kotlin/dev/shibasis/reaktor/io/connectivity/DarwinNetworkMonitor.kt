@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.io.connectivity

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_other
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_interface_type_wired
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_constrained
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_t
import platform.Network.nw_path_uses_interface_type
import platform.darwin.dispatch_queue_create

/**
 * iOS [NetworkMonitor] backed by Apple's native `NWPathMonitor` on a dedicated serial queue.
 *
 * Maps interface handoffs (Wi-Fi <-> Cellular <-> Wired), expensive routes (cellular/hotspot),
 * and constrained routes (Low Data Mode) with zero polling and clean cancellation on [close].
 */
class DarwinNetworkMonitor : NetworkMonitor {
    private val monitorState = NetworkMonitorState(NetworkStatus.Unknown)
    private val queue = dispatch_queue_create("dev.shibasis.reaktor.io.connectivity", null)
    private val monitor = nw_path_monitor_create()

    override val status: StateFlow<NetworkStatus> = monitorState.status
    override val reconnectTriggers: Flow<NetworkChange> = monitorState.reconnectTriggers

    init {
        nw_path_monitor_set_update_handler(monitor) { path ->
            monitorState.update(mapDarwinPath(path))
        }
        nw_path_monitor_set_queue(monitor, queue)
        nw_path_monitor_start(monitor)
    }

    override fun close() {
        if (!monitorState.markClosed()) return
        nw_path_monitor_cancel(monitor)
    }
}

private fun mapDarwinPath(path: nw_path_t): NetworkStatus {
    if (nw_path_get_status(path) != nw_path_status_satisfied) {
        return NetworkStatus.Offline
    }
    val transport = when {
        nw_path_uses_interface_type(path, nw_interface_type_wifi) -> NetworkTransport.Wifi
        nw_path_uses_interface_type(path, nw_interface_type_cellular) -> NetworkTransport.Cellular
        nw_path_uses_interface_type(path, nw_interface_type_wired) -> NetworkTransport.Ethernet
        nw_path_uses_interface_type(path, nw_interface_type_other) -> NetworkTransport.Other
        else -> NetworkTransport.Unknown
    }
    return NetworkStatus.Online(
        transport = transport,
        metered = nw_path_is_expensive(path),
        constrained = nw_path_is_constrained(path),
        validated = true,
    )
}
