package dev.shibasis.reaktor.io.connectivity

import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkMonitorTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.NetworkMonitor = null
    }

    @Test
    fun suppressesInitialColdStartAndEmitsOnRegainHandoffAndLoss() = runTest {
        val monitor = FakeNetworkMonitor(NetworkStatus.Unknown)
        val changes = mutableListOf<NetworkChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            monitor.reconnectTriggers.collect { changes += it }
        }

        assertFalse(monitor.status.value.isOnline)
        assertNull(monitor.goOnline(NetworkTransport.Wifi))
        runCurrent()
        assertTrue(monitor.status.value.isOnline)
        assertEquals(emptyList(), changes)

        assertNull(monitor.goOnline(NetworkTransport.Wifi))
        runCurrent()
        assertEquals(emptyList(), changes)

        val handoff = monitor.goOnline(NetworkTransport.Cellular, metered = true, constrained = false)
        assertEquals(NetworkChange.TransportChanged(NetworkTransport.Wifi, NetworkTransport.Cellular), handoff)
        assertTrue(requireNotNull(handoff).shouldReconnect)

        val lost = monitor.goOffline()
        assertEquals(NetworkChange.Lost, lost)
        assertFalse(requireNotNull(lost).shouldReconnect)
        assertFalse(monitor.status.value.isOnline)

        val regained = monitor.goOnline(NetworkTransport.Cellular, metered = true, constrained = true)
        runCurrent()
        assertEquals(
            NetworkChange.Regained(
                NetworkStatus.Online(
                    transport = NetworkTransport.Cellular,
                    metered = true,
                    constrained = true,
                    validated = true,
                ),
            ),
            regained,
        )
        assertEquals(listOf(handoff, lost, regained), changes)

        collector.cancel()
    }

    @Test
    fun handlesCaptivePortalValidationAndMetadataOnlyUpdates() = runTest {
        val monitor = FakeNetworkMonitor(
            NetworkStatus.Online(transport = NetworkTransport.Wifi, validated = false),
        )
        val changes = mutableListOf<NetworkChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            monitor.reconnectTriggers.collect { changes += it }
        }

        val validated = monitor.goOnline(transport = NetworkTransport.Wifi, validated = true)
        assertEquals(
            NetworkChange.Regained(NetworkStatus.Online(transport = NetworkTransport.Wifi, validated = true)),
            validated,
        )

        val metadataOnly = monitor.goOnline(
            transport = NetworkTransport.Wifi,
            metered = true,
            constrained = true,
            validated = true,
        )
        runCurrent()
        assertNull(metadataOnly)
        assertEquals(
            NetworkStatus.Online(
                transport = NetworkTransport.Wifi,
                metered = true,
                constrained = true,
                validated = true,
            ),
            monitor.status.value,
        )
        assertEquals(listOf(validated), changes)

        collector.cancel()
    }

    @Test
    fun closeIsIdempotentAndSuppressesFurtherUpdates() = runTest {
        val monitor = FakeNetworkMonitor(NetworkStatus.Offline)
        val changes = mutableListOf<NetworkChange>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            monitor.reconnectTriggers.collect { changes += it }
        }

        assertFalse(monitor.closed)
        monitor.close()
        monitor.close()
        assertTrue(monitor.closed)

        assertNull(monitor.goOnline(NetworkTransport.Wifi))
        runCurrent()
        assertEquals(NetworkStatus.Offline, monitor.status.value)
        assertEquals(emptyList(), changes)

        collector.cancel()
    }

    @Test
    fun featureSlotStoresAndClearsNetworkMonitor() {
        val fake = FakeNetworkMonitor(NetworkStatus.Online(NetworkTransport.Ethernet))
        Feature.NetworkMonitor = fake
        assertSame(fake, Feature.NetworkMonitor)
        assertEquals(NetworkStatus.Online(NetworkTransport.Ethernet), Feature.NetworkMonitor?.status?.value)
    }
}
