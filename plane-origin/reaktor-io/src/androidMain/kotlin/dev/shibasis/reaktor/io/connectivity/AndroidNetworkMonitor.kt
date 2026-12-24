package dev.shibasis.reaktor.io.connectivity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Android [NetworkMonitor] backed by [ConnectivityManager.registerDefaultNetworkCallback].
 *
 * Stores only [ConnectivityManager] (never an `Activity`) and degrades cleanly to
 * [NetworkStatus.Unknown] if the host manifest intentionally omits `ACCESS_NETWORK_STATE`.
 */
class AndroidNetworkMonitor(context: Context) : NetworkMonitor {
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val monitorState = NetworkMonitorState(readCurrentStatus(connectivityManager))
    private val callback: ConnectivityManager.NetworkCallback? = registerCallback(connectivityManager, monitorState)

    override val status: StateFlow<NetworkStatus> = monitorState.status
    override val reconnectTriggers: Flow<NetworkChange> = monitorState.reconnectTriggers

    override fun close() {
        if (!monitorState.markClosed()) return
        val registered = callback ?: return
        runCatching { connectivityManager?.unregisterNetworkCallback(registered) }.getOrNull()
    }
}

internal data class AndroidCapabilitiesReading(
    val hasInternet: Boolean,
    val validated: Boolean,
    val metered: Boolean,
    val constrained: Boolean,
    val transports: Set<Int>,
)

internal fun mapAndroidCapabilities(reading: AndroidCapabilitiesReading): NetworkStatus {
    if (!reading.hasInternet) return NetworkStatus.Offline
    val transport = when {
        NetworkCapabilities.TRANSPORT_VPN in reading.transports -> NetworkTransport.Vpn
        NetworkCapabilities.TRANSPORT_WIFI in reading.transports -> NetworkTransport.Wifi
        NetworkCapabilities.TRANSPORT_CELLULAR in reading.transports -> NetworkTransport.Cellular
        NetworkCapabilities.TRANSPORT_ETHERNET in reading.transports -> NetworkTransport.Ethernet
        reading.transports.any { it in OTHER_ANDROID_TRANSPORTS } -> NetworkTransport.Other
        else -> NetworkTransport.Unknown
    }
    return NetworkStatus.Online(
        transport = transport,
        metered = reading.metered,
        constrained = reading.constrained,
        validated = reading.validated,
    )
}

private fun readCurrentStatus(manager: ConnectivityManager?): NetworkStatus {
    if (manager == null) return NetworkStatus.Unknown
    return runCatching {
        val active = manager.activeNetwork ?: return@runCatching NetworkStatus.Offline
        val capabilities = manager.getNetworkCapabilities(active) ?: return@runCatching NetworkStatus.Offline
        capabilities.toNetworkStatus()
    }.getOrDefault(NetworkStatus.Unknown)
}

private fun registerCallback(
    manager: ConnectivityManager?,
    monitorState: NetworkMonitorState,
): ConnectivityManager.NetworkCallback? {
    if (manager == null) return null
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runCatching { manager.getNetworkCapabilities(network)?.toNetworkStatus() }
                .getOrNull()
                ?.let(monitorState::update)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            monitorState.update(networkCapabilities.toNetworkStatus())
        }

        override fun onLost(network: Network) {
            val active = runCatching { manager.activeNetwork }.getOrNull()
            val replacement = if (active == null || active == network) {
                NetworkStatus.Offline
            } else {
                runCatching { manager.getNetworkCapabilities(active)?.toNetworkStatus() }
                    .getOrNull()
                    ?: NetworkStatus.Offline
            }
            monitorState.update(replacement)
        }

        override fun onUnavailable() {
            monitorState.update(NetworkStatus.Offline)
        }
    }
    return runCatching {
        manager.registerDefaultNetworkCallback(callback)
        callback
    }.getOrNull()
}

private fun NetworkCapabilities.toNetworkStatus(): NetworkStatus {
    val transports = buildSet {
        KNOWN_ANDROID_TRANSPORTS.forEach { transport ->
            if (hasTransport(transport)) add(transport)
        }
    }
    val constrained = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
    return mapAndroidCapabilities(
        AndroidCapabilitiesReading(
            hasInternet = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            validated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            metered = !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            constrained = constrained,
            transports = transports,
        ),
    )
}

private val OTHER_ANDROID_TRANSPORTS = setOf(
    NetworkCapabilities.TRANSPORT_BLUETOOTH,
    NetworkCapabilities.TRANSPORT_WIFI_AWARE,
    NetworkCapabilities.TRANSPORT_LOWPAN,
    NetworkCapabilities.TRANSPORT_USB,
)

private val KNOWN_ANDROID_TRANSPORTS = listOf(
    NetworkCapabilities.TRANSPORT_VPN,
    NetworkCapabilities.TRANSPORT_WIFI,
    NetworkCapabilities.TRANSPORT_CELLULAR,
    NetworkCapabilities.TRANSPORT_ETHERNET,
    NetworkCapabilities.TRANSPORT_BLUETOOTH,
    NetworkCapabilities.TRANSPORT_WIFI_AWARE,
    NetworkCapabilities.TRANSPORT_LOWPAN,
    NetworkCapabilities.TRANSPORT_USB,
)
