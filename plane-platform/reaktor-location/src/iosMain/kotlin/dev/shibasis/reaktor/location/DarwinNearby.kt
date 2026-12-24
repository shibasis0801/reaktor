package dev.shibasis.reaktor.location

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCentralManagerOptionShowPowerAlertKey
import platform.CoreBluetooth.CBCentralManagerScanOptionAllowDuplicatesKey
import platform.CoreBluetooth.CBManager
import platform.CoreBluetooth.CBManagerAuthorizationAllowedAlways
import platform.CoreBluetooth.CBManagerAuthorizationNotDetermined
import platform.CoreBluetooth.CBManagerState
import platform.CoreBluetooth.CBManagerStatePoweredOff
import platform.CoreBluetooth.CBManagerStatePoweredOn
import platform.CoreBluetooth.CBManagerStateResetting
import platform.CoreBluetooth.CBManagerStateUnauthorized
import platform.CoreBluetooth.CBManagerStateUnknown
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralManager
import platform.CoreBluetooth.CBPeripheralManagerDelegateProtocol
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSDate
import platform.Foundation.NSNumber
import platform.Foundation.timeIntervalSince1970
import platform.darwin.NSObject
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t

class DarwinNearby : NearbyAdapter<Unit>(Unit) {
    private val queue = dispatch_queue_create("dev.shibasis.reaktor.nearby", null)

    override suspend fun availability(): NearbyAvailability =
        if (CBManager.authorization != CBManagerAuthorizationAllowedAlways) NearbyAvailability.PermissionRequired
        else settled(ReadyMillis).availability()

    override suspend fun requestPermission(): NearbyAvailability =
        if (CBManager.authorization == CBManagerAuthorizationNotDetermined) settled(PromptMillis).availability()
        else availability()

    override fun beacon(beacon: String): Flow<NearbySighting> = callbackFlow {
        val radio = Radio(beacon.uppercase(), queue) { trySend(it) }
        awaitClose { radio.stop() }
    }

    private suspend fun settled(timeoutMillis: Long): CBManagerState {
        val probe = Probe(queue)
        return try {
            withTimeoutOrNull(timeoutMillis) { probe.state.await() } ?: CBManagerStateUnknown
        } finally {
            probe.close()
        }
    }

    private fun CBManagerState.availability(): NearbyAvailability = when (this) {
        CBManagerStatePoweredOn -> NearbyAvailability.Available
        CBManagerStatePoweredOff, CBManagerStateUnknown, CBManagerStateResetting -> NearbyAvailability.Off
        CBManagerStateUnauthorized -> NearbyAvailability.PermissionRequired
        else -> NearbyAvailability.Unsupported
    }

    private class Radio(own: String, queue: dispatch_queue_t?, heard: (NearbySighting) -> Unit) {
        private val listening = CentralDelegate(
            onState = { central ->
                if (central.state == CBManagerStatePoweredOn) {
                    central.scanForPeripheralsWithServices(null, mapOf<Any?, Any?>(CBCentralManagerScanOptionAllowDuplicatesKey to true))
                }
            },
            onAdvertisement = { advertisement, rssi ->
                val strength = rssi.intValue
                if (strength != UnavailableRssi) {
                    (advertisement[CBAdvertisementDataServiceUUIDsKey] as? List<*>).orEmpty()
                        .filterIsInstance<CBUUID>()
                        .map { it.UUIDString.uppercase() }
                        .filter { it != own && Beacons.shares(it, own) }
                        .forEach { heard(NearbySighting(it, strength, nowMillis())) }
                }
            },
        )
        private val advertising = PeripheralDelegate { peripheral ->
            if (peripheral.state == CBManagerStatePoweredOn) {
                peripheral.startAdvertising(mapOf<Any?, Any?>(CBAdvertisementDataServiceUUIDsKey to listOf(CBUUID.UUIDWithString(own))))
            }
        }
        private val scanner = CBCentralManager(listening, queue, mapOf<Any?, Any?>(CBCentralManagerOptionShowPowerAlertKey to false))
        private val advertiser = CBPeripheralManager(advertising, queue, null)

        fun stop() {
            scanner.stopScan()
            advertiser.stopAdvertising()
            scanner.delegate = null
            advertiser.delegate = null
        }

        private fun nowMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
    }

    private class Probe(queue: dispatch_queue_t?) {
        val state = CompletableDeferred<CBManagerState>()
        private val delegate = CentralDelegate(
            onState = { central -> if (central.state != CBManagerStateUnknown && central.state != CBManagerStateResetting) state.complete(central.state) },
            onAdvertisement = { _, _ -> },
        )
        private val manager = CBCentralManager(delegate, queue, mapOf<Any?, Any?>(CBCentralManagerOptionShowPowerAlertKey to false))

        fun close() {
            manager.delegate = null
        }
    }

    private class CentralDelegate(
        private val onState: (CBCentralManager) -> Unit,
        private val onAdvertisement: (Map<Any?, *>, NSNumber) -> Unit,
    ) : NSObject(), CBCentralManagerDelegateProtocol {
        override fun centralManagerDidUpdateState(central: CBCentralManager) = onState(central)

        override fun centralManager(
            central: CBCentralManager,
            didDiscoverPeripheral: CBPeripheral,
            advertisementData: Map<Any?, *>,
            RSSI: NSNumber,
        ) = onAdvertisement(advertisementData, RSSI)
    }

    private class PeripheralDelegate(
        private val onState: (CBPeripheralManager) -> Unit,
    ) : NSObject(), CBPeripheralManagerDelegateProtocol {
        override fun peripheralManagerDidUpdateState(peripheral: CBPeripheralManager) = onState(peripheral)
    }

    private companion object {
        const val ReadyMillis = 1_500L
        const val PromptMillis = 120_000L
        const val UnavailableRssi = 127
    }
}
