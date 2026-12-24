package dev.shibasis.reaktor.io.connectivity

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Coarse physical or tunnel transport backing the active route. */
enum class NetworkTransport {
    Wifi,
    Cellular,
    Ethernet,
    Vpn,
    Other,
    Unknown,
}

/** Observed connectivity snapshot across mobile, desktop, browser, and worker targets. */
sealed interface NetworkStatus {
    val isOnline: Boolean
        get() = this is Online

    data class Online(
        val transport: NetworkTransport,
        val metered: Boolean = false,
        val constrained: Boolean = false,
        val validated: Boolean = true,
    ) : NetworkStatus

    data object Offline : NetworkStatus

    data object Unknown : NetworkStatus
}

/** Significant connectivity transition emitted on [NetworkMonitor.reconnectTriggers]. */
sealed interface NetworkChange {
    val shouldReconnect: Boolean
        get() = this !is Lost

    /** Connectivity recovered from [NetworkStatus.Offline] or completed captive-portal validation. */
    data class Regained(val status: NetworkStatus.Online) : NetworkChange

    /** Active transport handed off between interfaces (e.g., Wi-Fi <-> Cellular or VPN toggle). */
    data class TransportChanged(
        val from: NetworkTransport,
        val to: NetworkTransport,
    ) : NetworkChange

    /** Active connectivity dropped to [NetworkStatus.Offline]. */
    data object Lost : NetworkChange
}

/**
 * Cross-platform network reachability and transport-handoff observer.
 *
 * Implementations observe OS callbacks directly with zero idle polling at rest.
 */
interface NetworkMonitor : AutoCloseable {
    val status: StateFlow<NetworkStatus>
    val reconnectTriggers: Flow<NetworkChange>

    override fun close()
}

/** Host-registered network monitor slot mirroring [dev.shibasis.reaktor.core.lifecycle.AppLifecycle]. */
@Suppress("PropertyName")
var Feature.NetworkMonitor by CreateSlot<NetworkMonitor>()

internal class NetworkMonitorState(
    initial: NetworkStatus = NetworkStatus.Unknown,
) {
    private val lock = SynchronizedObject()
    private var closed = false
    private val mutableStatus = MutableStateFlow(initial)
    private val mutableChanges = MutableSharedFlow<NetworkChange>(
        replay = 0,
        extraBufferCapacity = CHANGE_EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val status: StateFlow<NetworkStatus> = mutableStatus.asStateFlow()
    val reconnectTriggers: Flow<NetworkChange> = mutableChanges.asSharedFlow()

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun update(next: NetworkStatus): NetworkChange? {
        val change = synchronized(lock) {
            if (closed) return null
            val previous = mutableStatus.value
            if (previous == next) return null
            mutableStatus.value = next
            classifyNetworkChange(previous, next)
        }
        if (change != null) {
            mutableChanges.tryEmit(change)
        }
        return change
    }

    fun markClosed(): Boolean = synchronized(lock) {
        if (closed) return false
        closed = true
        true
    }

    private companion object {
        const val CHANGE_EVENT_BUFFER = 32
    }
}

internal fun classifyNetworkChange(
    previous: NetworkStatus,
    next: NetworkStatus,
): NetworkChange? = when {
    previous is NetworkStatus.Offline && next is NetworkStatus.Online -> NetworkChange.Regained(next)

    previous is NetworkStatus.Online && next is NetworkStatus.Offline -> NetworkChange.Lost

    previous is NetworkStatus.Online && next is NetworkStatus.Online -> when {
        previous.transport != next.transport -> NetworkChange.TransportChanged(previous.transport, next.transport)
        !previous.validated && next.validated -> NetworkChange.Regained(next)
        else -> null
    }

    else -> null
}

/** Deterministic in-memory [NetworkMonitor] test double for common and platform unit tests. */
class FakeNetworkMonitor(
    initialStatus: NetworkStatus = NetworkStatus.Unknown,
) : NetworkMonitor {
    private val monitorState = NetworkMonitorState(initialStatus)

    override val status: StateFlow<NetworkStatus> = monitorState.status
    override val reconnectTriggers: Flow<NetworkChange> = monitorState.reconnectTriggers

    val closed: Boolean
        get() = monitorState.isClosed

    fun update(next: NetworkStatus): NetworkChange? = monitorState.update(next)

    fun goOnline(
        transport: NetworkTransport = NetworkTransport.Wifi,
        metered: Boolean = false,
        constrained: Boolean = false,
        validated: Boolean = true,
    ): NetworkChange? = update(
        NetworkStatus.Online(
            transport = transport,
            metered = metered,
            constrained = constrained,
            validated = validated,
        ),
    )

    fun goOffline(): NetworkChange? = update(NetworkStatus.Offline)

    override fun close() {
        monitorState.markClosed()
    }
}
