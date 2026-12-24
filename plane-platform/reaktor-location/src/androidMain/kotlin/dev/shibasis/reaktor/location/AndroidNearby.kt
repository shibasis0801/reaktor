package dev.shibasis.reaktor.location

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import dev.shibasis.reaktor.core.adapters.PermissionAdapter
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.UUID

class AndroidNearby(
    context: Context,
    private val permissions: PermissionAdapter<*>? = null,
) : NearbyAdapter<Context>(context.applicationContext) {
    private val appContext = context.applicationContext

    private val bluetooth: BluetoothAdapter?
        get() = appContext.getSystemService(BluetoothManager::class.java)?.adapter

    override suspend fun availability(): NearbyAvailability {
        val radio = bluetooth ?: return NearbyAvailability.Unsupported
        return when {
            !appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) -> NearbyAvailability.Unsupported
            !declared() -> NearbyAvailability.Unsupported
            !granted() -> NearbyAvailability.PermissionRequired
            !radio.isEnabled || !scanningLocationReady() -> NearbyAvailability.Off
            !radio.isMultipleAdvertisementSupported -> NearbyAvailability.Unsupported
            else -> NearbyAvailability.Available
        }
    }

    override suspend fun requestPermission(): NearbyAvailability {
        if (declared() && !granted()) permissions?.request(*required())
        return availability()
    }

    override fun beacon(beacon: String): Flow<NearbySighting> = callbackFlow {
        val own = UUID.fromString(beacon)
        val namespace = own.mostSignificantBits and NamespaceMask
        val radio = Radio(own, namespace) { trySend(it) }
        val power = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> radio.start()
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> radio.forget()
                }
            }
        }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(power, filter, Context.RECEIVER_EXPORTED)
        } else {
            appContext.registerReceiver(power, filter)
        }
        radio.start()
        awaitClose {
            appContext.unregisterReceiver(power)
            radio.stop()
        }
    }

    private inner class Radio(
        private val own: UUID,
        private val namespace: Long,
        private val heard: (NearbySighting) -> Unit,
    ) {
        private val lock = Any()
        private var running: Pair<BluetoothLeAdvertiser, BluetoothLeScanner>? = null
        private val advertising = object : AdvertiseCallback() {}
        private val scanning: ScanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                saw(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::saw)
            }

            override fun onScanFailed(errorCode: Int) {
                stop()
            }
        }

        @SuppressLint("MissingPermission")
        fun start(): Unit = synchronized(lock) {
            if (running != null || !granted()) return
            val radio = bluetooth?.takeIf { it.isEnabled } ?: return
            val advertiser = radio.bluetoothLeAdvertiser ?: return
            val scanner = radio.bluetoothLeScanner ?: return
            advertiser.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(false)
                    .setTimeout(0)
                    .build(),
                AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .addServiceUuid(ParcelUuid(own))
                    .build(),
                advertising,
            )
            scanner.startScan(
                listOf(
                    ScanFilter.Builder()
                        .setServiceUuid(ParcelUuid(UUID(namespace, 0)), ParcelUuid(UUID(NamespaceMask, 0)))
                        .build(),
                ),
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setReportDelay(0)
                    .build(),
                scanning,
            )
            running = advertiser to scanner
        }

        @SuppressLint("MissingPermission")
        fun stop(): Unit = synchronized(lock) {
            val (advertiser, scanner) = running ?: return
            running = null
            runCatching { scanner.stopScan(scanning) }
            runCatching { advertiser.stopAdvertising(advertising) }
        }

        fun forget(): Unit = synchronized(lock) { running = null }

        private fun saw(result: ScanResult) {
            result.scanRecord?.serviceUuids.orEmpty()
                .map { it.uuid }
                .filter { it != own && (it.mostSignificantBits and NamespaceMask) == namespace }
                .forEach { heard(NearbySighting(it.toString().uppercase(), result.rssi, System.currentTimeMillis())) }
        }
    }

    private fun required(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun declared(): Boolean {
        val manager = appContext.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(appContext.packageName, PackageManager.GET_PERMISSIONS)
        }
        val requested = info.requestedPermissions.orEmpty().toSet()
        return required().all { it in requested }
    }

    private fun granted(): Boolean =
        required().all { appContext.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun scanningLocationReady(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
        val location = appContext.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            location.isLocationEnabled
        } else {
            location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    private companion object {
        const val NamespaceMask = -0x100000000L
    }
}
