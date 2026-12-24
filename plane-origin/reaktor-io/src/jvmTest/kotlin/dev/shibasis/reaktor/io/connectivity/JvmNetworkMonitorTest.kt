package dev.shibasis.reaktor.io.connectivity

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class JvmNetworkMonitorTest {
    @Test
    fun classifiesActiveJvmInterfacesAndIgnoresLoopbackOrDownEntries() {
        val offline = classifyJvmInterfaces(
            listOf(
                iface("lo0", "Loopback", isLoopback = true),
                iface("en0", "Wi-Fi", isUp = false),
                iface("utun0", "Tunnel", hasRoutableAddress = false),
            ),
        )
        assertEquals(NetworkStatus.Offline, offline)

        val wifi = classifyJvmInterfaces(listOf(iface("wlan0", "Wi-Fi")))
        assertEquals(NetworkStatus.Online(NetworkTransport.Wifi), wifi)

        val prioritized = classifyJvmInterfaces(
            listOf(iface("utun2", "VPN"), iface("eth0", "Ethernet")),
        )
        assertEquals(NetworkStatus.Online(NetworkTransport.Ethernet), prioritized)

        val vpnOnly = classifyJvmInterfaces(listOf(iface("wg0", "WireGuard")))
        assertEquals(NetworkStatus.Online(NetworkTransport.Vpn), vpnOnly)
    }

    @Test
    fun supportsOnDemandRefreshAndExplicitStartStopPolling() = runTest {
        val probed = AtomicReference<NetworkStatus>(NetworkStatus.Offline)
        val polled = CountDownLatch(1)
        val monitor = JvmNetworkMonitor(
            probe = {
                val current = probed.get()
                if (current is NetworkStatus.Online && current.transport == NetworkTransport.Ethernet) {
                    polled.countDown()
                }
                current
            },
        )
        val changes = mutableListOf<NetworkChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            monitor.reconnectTriggers.collect { changes += it }
        }

        assertEquals(NetworkStatus.Offline, monitor.status.value)

        probed.set(NetworkStatus.Online(NetworkTransport.Wifi))
        val regained = monitor.refresh()
        runCurrent()
        assertEquals(NetworkChange.Regained(NetworkStatus.Online(NetworkTransport.Wifi)), regained)

        probed.set(NetworkStatus.Online(NetworkTransport.Ethernet))
        monitor.start(interval = 10.milliseconds)
        assertTrue(polled.await(2, TimeUnit.SECONDS))
        monitor.stop()
        runCurrent()
        assertEquals(NetworkStatus.Online(NetworkTransport.Ethernet), monitor.status.value)

        monitor.close()
        monitor.close()
        probed.set(NetworkStatus.Offline)
        assertNull(monitor.refresh())
        assertTrue(changes.contains(NetworkChange.Regained(NetworkStatus.Online(NetworkTransport.Wifi))))

        collector.cancel()
    }

    private fun iface(
        name: String,
        displayName: String,
        isUp: Boolean = true,
        isLoopback: Boolean = false,
        hasRoutableAddress: Boolean = true,
    ) = JvmInterfaceInfo(
        name = name,
        displayName = displayName,
        isUp = isUp,
        isLoopback = isLoopback,
        isVirtual = false,
        hasRoutableAddress = hasRoutableAddress,
    )
}
