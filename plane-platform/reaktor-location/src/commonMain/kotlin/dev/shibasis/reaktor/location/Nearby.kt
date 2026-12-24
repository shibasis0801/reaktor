package dev.shibasis.reaktor.location

import dev.shibasis.reaktor.core.framework.Adapter
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.coroutines.flow.Flow

enum class NearbyAvailability {
    Available,
    PermissionRequired,
    Off,
    Unsupported,
}

data class NearbySighting(
    val beacon: String,
    val rssi: Int,
    val atMillis: Long,
)

abstract class NearbyAdapter<Controller>(controller: Controller) : Adapter<Controller>(controller) {
    abstract suspend fun availability(): NearbyAvailability

    abstract suspend fun requestPermission(): NearbyAvailability

    abstract fun beacon(beacon: String): Flow<NearbySighting>
}

var Feature.Nearby by CreateSlot<NearbyAdapter<*>>()

object Beacons {
    private const val NamespaceDigits = 8
    private const val PayloadDigits = 24

    fun of(namespace: String, payload: String): String {
        require(namespace.length == NamespaceDigits && payload.length == PayloadDigits && (namespace + payload).all(::isHex)) {
            "A beacon is $NamespaceDigits namespace and $PayloadDigits payload hex digits"
        }
        val hex = (namespace + payload).uppercase()
        return listOf(hex.substring(0, 8), hex.substring(8, 12), hex.substring(12, 16), hex.substring(16, 20), hex.substring(20))
            .joinToString("-")
    }

    fun namespace(beacon: String): String = beacon.take(NamespaceDigits).uppercase()

    fun payload(beacon: String): String = beacon.replace("-", "").drop(NamespaceDigits).uppercase()

    fun shares(beacon: String, other: String): Boolean = namespace(beacon) == namespace(other)

    private fun isHex(digit: Char): Boolean = digit in '0'..'9' || digit.lowercaseChar() in 'a'..'f'
}
