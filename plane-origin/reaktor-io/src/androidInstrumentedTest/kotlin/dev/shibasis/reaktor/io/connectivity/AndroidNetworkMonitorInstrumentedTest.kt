package dev.shibasis.reaktor.io.connectivity

import androidx.test.platform.app.InstrumentationRegistry
import dev.shibasis.reaktor.core.framework.Feature
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AndroidNetworkMonitorInstrumentedTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.NetworkMonitor = null
    }

    @Test
    fun readsConnectivityStateRegistersCallbackAndClosesIdempotently() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val monitor = AndroidNetworkMonitor(context)
        try {
            val snapshot = monitor.status.value
            assertTrue(
                snapshot is NetworkStatus.Online || snapshot is NetworkStatus.Offline,
                "Expected ConnectivityManager with ACCESS_NETWORK_STATE to report Online or Offline, got $snapshot",
            )
            Feature.NetworkMonitor = monitor
            assertSame(monitor, Feature.NetworkMonitor)
        } finally {
            monitor.close()
            monitor.close()
        }
    }

    @Test
    fun acceptsApplicationContextDirectly() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val monitor = AndroidNetworkMonitor(appContext)
        try {
            val snapshot = monitor.status.value
            assertTrue(snapshot is NetworkStatus.Online || snapshot is NetworkStatus.Offline)
        } finally {
            monitor.close()
        }
    }
}
