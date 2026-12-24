package dev.shibasis.reaktor.io.connectivity

import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DarwinNetworkMonitorTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.NetworkMonitor = null
    }

    @Test
    fun startsPathMonitorExposesStatusAndClosesIdempotently() = runTest {
        val monitor = DarwinNetworkMonitor()
        try {
            val initial = monitor.status.value
            assertTrue(initial.isValidSnapshot())

            val observed = withContext(Dispatchers.Default) {
                withTimeoutOrNull(PATH_UPDATE_TIMEOUT) {
                    monitor.status.first { it !is NetworkStatus.Unknown }
                }
            }
            assertNotNull(observed, "Expected NWPathMonitor to deliver an initial path update on iOS Simulator")
            assertTrue(observed is NetworkStatus.Online || observed is NetworkStatus.Offline)
        } finally {
            monitor.close()
            monitor.close()
        }

        assertTrue(monitor.status.value.isValidSnapshot())
    }

    @Test
    fun registersAndClearsFeatureSlotCleanly() {
        val monitor = DarwinNetworkMonitor()
        try {
            Feature.NetworkMonitor = monitor
            assertSame(monitor, Feature.NetworkMonitor)
            assertTrue(Feature.NetworkMonitor?.status?.value?.isValidSnapshot() == true)
        } finally {
            monitor.close()
            Feature.NetworkMonitor = null
        }
    }

    private fun NetworkStatus.isValidSnapshot(): Boolean = when (this) {
        is NetworkStatus.Online,
        NetworkStatus.Offline,
        NetworkStatus.Unknown,
        -> true
    }

    private companion object {
        val PATH_UPDATE_TIMEOUT = 5.seconds
    }
}
