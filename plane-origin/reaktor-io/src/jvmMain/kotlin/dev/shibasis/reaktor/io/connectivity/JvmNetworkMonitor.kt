package dev.shibasis.reaktor.io.connectivity

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * JVM [NetworkMonitor] backed by [NetworkInterface] probing with zero idle threads by default.
 *
 * Call [refresh] on demand (e.g. window focus, system wake, or socket failure) or opt into periodic
 * daemon polling via [start] / [stop] or [pollInterval].
 */
class JvmNetworkMonitor(
    private val probe: () -> NetworkStatus = ::probeJvmNetworkStatus,
    pollInterval: Duration? = null,
) : NetworkMonitor {
    private val monitorState = NetworkMonitorState(runCatching(probe).getOrDefault(NetworkStatus.Unknown))
    private val schedulerLock = SynchronizedObject()
    private var scheduler: ScheduledExecutorService? = null

    override val status: StateFlow<NetworkStatus> = monitorState.status
    override val reconnectTriggers: Flow<NetworkChange> = monitorState.reconnectTriggers

    init {
        if (pollInterval != null) {
            start(pollInterval)
        }
    }

    fun refresh(): NetworkChange? {
        if (monitorState.isClosed) return null
        val observed = runCatching(probe).getOrDefault(NetworkStatus.Unknown)
        return monitorState.update(observed)
    }

    fun update(next: NetworkStatus): NetworkChange? = monitorState.update(next)

    fun start(interval: Duration = DEFAULT_POLL_INTERVAL) {
        require(interval.isPositive() && interval.isFinite()) {
            "Poll interval must be positive and finite, got $interval"
        }
        val periodMillis = interval.inWholeMilliseconds.coerceAtLeast(1L)
        synchronized(schedulerLock) {
            if (monitorState.isClosed) return
            scheduler?.shutdownNow()
            val executor = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "reaktor-jvm-network-monitor").apply { isDaemon = true }
            }
            executor.scheduleWithFixedDelay(
                { ignoreFailure { refresh() } },
                periodMillis,
                periodMillis,
                TimeUnit.MILLISECONDS,
            )
            scheduler = executor
        }
    }

    fun stop() {
        val current = synchronized(schedulerLock) {
            scheduler.also { scheduler = null }
        }
        current?.shutdownNow()
    }

    override fun close() {
        if (!monitorState.markClosed()) return
        stop()
    }

    private companion object {
        val DEFAULT_POLL_INTERVAL = 5.seconds
    }
}

internal data class JvmInterfaceInfo(
    val name: String,
    val displayName: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val isVirtual: Boolean,
    val hasRoutableAddress: Boolean,
)

internal fun classifyJvmInterfaces(interfaces: List<JvmInterfaceInfo>): NetworkStatus {
    val transports = interfaces
        .filter { it.isUp && !it.isLoopback && !it.isVirtual && it.hasRoutableAddress }
        .map { classifyInterfaceTransport(it.name, it.displayName) }
        .toSet()
    if (transports.isEmpty()) return NetworkStatus.Offline
    val primary = JVM_TRANSPORT_PRIORITY.firstOrNull { it in transports } ?: NetworkTransport.Other
    return NetworkStatus.Online(
        transport = primary,
        metered = primary == NetworkTransport.Cellular,
        constrained = false,
        validated = true,
    )
}

fun probeJvmNetworkStatus(): NetworkStatus = runCatching {
    val entries = NetworkInterface.getNetworkInterfaces()
        ?.toList()
        .orEmpty()
        .map { iface ->
            val routable = iface.inetAddresses.toList().any { address ->
                !address.isLoopbackAddress && !address.isLinkLocalAddress && !address.isAnyLocalAddress
            }
            JvmInterfaceInfo(
                name = iface.name.orEmpty(),
                displayName = iface.displayName.orEmpty(),
                isUp = iface.isUp,
                isLoopback = iface.isLoopback,
                isVirtual = iface.isVirtual,
                hasRoutableAddress = routable,
            )
        }
    classifyJvmInterfaces(entries)
}.getOrDefault(NetworkStatus.Unknown)

private fun classifyInterfaceTransport(name: String, displayName: String): NetworkTransport {
    val loweredName = name.lowercase()
    val loweredDisplay = displayName.lowercase()
    return when {
        VPN_PREFIXES.any(loweredName::startsWith) -> NetworkTransport.Vpn

        WIFI_PREFIXES.any(loweredName::startsWith) || WIFI_TOKENS.any(loweredDisplay::contains) -> NetworkTransport.Wifi

        CELLULAR_PREFIXES.any(loweredName::startsWith) -> NetworkTransport.Cellular

        ETHERNET_PREFIXES.any(loweredName::startsWith) ||
            loweredDisplay.contains("ethernet") -> NetworkTransport.Ethernet

        else -> NetworkTransport.Other
    }
}

private val JVM_TRANSPORT_PRIORITY = listOf(
    NetworkTransport.Ethernet,
    NetworkTransport.Wifi,
    NetworkTransport.Cellular,
    NetworkTransport.Vpn,
    NetworkTransport.Other,
)

private val VPN_PREFIXES = listOf("utun", "tun", "tap", "wg", "ppp", "tailscale", "ipsec")
private val WIFI_PREFIXES = listOf("wlan", "wl", "wi-fi", "wifi", "airport")
private val WIFI_TOKENS = listOf("wi-fi", "wireless", "wlan")
private val CELLULAR_PREFIXES = listOf("wwan", "rmnet", "pdp_ip", "ccmni")
private val ETHERNET_PREFIXES = listOf("eth", "en", "em", "eno", "enp", "ens")

private inline fun ignoreFailure(block: () -> Unit) {
    runCatching(block).getOrNull()
}
