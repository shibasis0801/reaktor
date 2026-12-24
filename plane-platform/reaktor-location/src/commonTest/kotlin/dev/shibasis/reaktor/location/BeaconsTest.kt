package dev.shibasis.reaktor.location

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BeaconsTest {
    @Test
    fun aBeaconIsTheNamespaceAndPayloadAsOneUuid() {
        val beacon = Beacons.of("b5b07a50", "0123456789abcdef01234567")

        assertEquals("B5B07A50-0123-4567-89AB-CDEF01234567", beacon)
        assertEquals("B5B07A50", Beacons.namespace(beacon))
        assertEquals("0123456789ABCDEF01234567", Beacons.payload(beacon))
    }

    @Test
    fun beaconsShareANamespaceOnlyWhenTheirFirstFourBytesMatch() {
        val mine = Beacons.of("B5B07A50", "000000000000000000000001")

        assertTrue(Beacons.shares(mine, Beacons.of("b5b07a50", "FFFFFFFFFFFFFFFFFFFFFFFF")))
        assertFalse(Beacons.shares(mine, Beacons.of("B5B07A51", "000000000000000000000001")))
    }

    @Test
    fun aBeaconNeedsHexOfTheRightLength() {
        assertFailsWith<IllegalArgumentException> { Beacons.of("B5B07A5", "000000000000000000000001") }
        assertFailsWith<IllegalArgumentException> { Beacons.of("B5B07A50", "00000000000000000000000G") }
    }
}
