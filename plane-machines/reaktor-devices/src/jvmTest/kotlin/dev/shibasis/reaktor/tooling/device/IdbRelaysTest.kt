package dev.shibasis.reaktor.tooling.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class IdbRelaysTest {
    private fun relayThreads() = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("idb-forward-") }

    private fun awaitRelayThreads(expected: Int) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (relayThreads() != expected && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(expected, relayThreads())
    }

    @Test fun repeatedForwardsToOnePortShareOneRelayAndCloseReleasesEveryThread() {
        val baseline = relayThreads()
        val created = mutableListOf<Int>()
        val relays = IdbRelays { remotePort, localPort -> IdbRelay("/usr/bin/false", "fixture-device", remotePort, localPort).also { created += remotePort } }
        val first = relays.forward(4100, 0)
        repeat(20) { assertEquals(first, relays.forward(4100, 0)) }
        assertEquals(listOf(4100), created)
        awaitRelayThreads(baseline + 1)
        val second = relays.forward(4101, 0)
        assertNotEquals(first, second)
        awaitRelayThreads(baseline + 2)
        relays.remove(second)
        awaitRelayThreads(baseline + 1)
        relays.close()
        awaitRelayThreads(baseline)
        assertEquals(listOf(4100, 4101), created)
    }

    @Test fun aClosedRelayIsReplacedOnTheNextForward() {
        val baseline = relayThreads()
        var created = 0
        val relays = IdbRelays { remotePort, localPort -> IdbRelay("/usr/bin/false", "fixture-device", remotePort, localPort).also { created++ } }
        relays.remove(relays.forward(4200, 0))
        relays.forward(4200, 0)
        assertEquals(2, created)
        awaitRelayThreads(baseline + 1)
        relays.close()
        awaitRelayThreads(baseline)
    }
}
