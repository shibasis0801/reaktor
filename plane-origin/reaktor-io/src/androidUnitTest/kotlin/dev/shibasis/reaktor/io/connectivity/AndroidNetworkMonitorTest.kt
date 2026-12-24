package dev.shibasis.reaktor.io.connectivity

import android.net.NetworkCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals

class AndroidNetworkMonitorTest {
    @Test
    fun mapsPrimaryAndroidTransportsAndOfflineState() {
        assertEquals(
            NetworkStatus.Offline,
            mapAndroidCapabilities(
                reading(hasInternet = false, transports = setOf(NetworkCapabilities.TRANSPORT_WIFI)),
            ),
        )
        assertEquals(
            NetworkStatus.Online(NetworkTransport.Wifi),
            mapAndroidCapabilities(
                reading(transports = setOf(NetworkCapabilities.TRANSPORT_WIFI)),
            ),
        )
        assertEquals(
            NetworkStatus.Online(NetworkTransport.Cellular, metered = true, constrained = true),
            mapAndroidCapabilities(
                reading(
                    metered = true,
                    constrained = true,
                    transports = setOf(NetworkCapabilities.TRANSPORT_CELLULAR),
                ),
            ),
        )
        assertEquals(
            NetworkStatus.Online(NetworkTransport.Ethernet),
            mapAndroidCapabilities(reading(transports = setOf(NetworkCapabilities.TRANSPORT_ETHERNET))),
        )
    }

    @Test
    fun mapsVpnOtherAndUnknownAndroidTransports() {
        val vpnOverWifi = mapAndroidCapabilities(
            reading(transports = setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI)),
        )
        assertEquals(NetworkStatus.Online(NetworkTransport.Vpn), vpnOverWifi)

        val bluetooth = mapAndroidCapabilities(
            reading(
                validated = false,
                metered = true,
                transports = setOf(NetworkCapabilities.TRANSPORT_BLUETOOTH),
            ),
        )
        assertEquals(
            NetworkStatus.Online(NetworkTransport.Other, metered = true, constrained = false, validated = false),
            bluetooth,
        )

        val empty = mapAndroidCapabilities(reading(transports = emptySet()))
        assertEquals(NetworkStatus.Online(NetworkTransport.Unknown), empty)
    }

    @Test
    fun tracksWifiToCellularHandoffAndCaptivePortalValidationThroughState() {
        val state = NetworkMonitorState(
            mapAndroidCapabilities(
                reading(validated = false, transports = setOf(NetworkCapabilities.TRANSPORT_WIFI)),
            ),
        )

        val validated = state.update(
            mapAndroidCapabilities(
                reading(validated = true, transports = setOf(NetworkCapabilities.TRANSPORT_WIFI)),
            ),
        )
        assertEquals(
            NetworkChange.Regained(NetworkStatus.Online(NetworkTransport.Wifi, validated = true)),
            validated,
        )

        val handoff = state.update(
            mapAndroidCapabilities(
                reading(metered = true, transports = setOf(NetworkCapabilities.TRANSPORT_CELLULAR)),
            ),
        )
        assertEquals(
            NetworkChange.TransportChanged(NetworkTransport.Wifi, NetworkTransport.Cellular),
            handoff,
        )
    }

    private fun reading(
        hasInternet: Boolean = true,
        validated: Boolean = true,
        metered: Boolean = false,
        constrained: Boolean = false,
        transports: Set<Int> = emptySet(),
    ) = AndroidCapabilitiesReading(
        hasInternet = hasInternet,
        validated = validated,
        metered = metered,
        constrained = constrained,
        transports = transports,
    )
}
