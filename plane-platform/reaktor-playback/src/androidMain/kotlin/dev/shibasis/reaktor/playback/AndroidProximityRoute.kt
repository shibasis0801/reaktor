package dev.shibasis.reaktor.playback

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

internal class AndroidProximityRoute(
    app: Context,
    private val prefer: (AudioDeviceInfo?) -> Unit,
) : SensorEventListener {
    private val sensors = app.getSystemService(SensorManager::class.java)
    private val sensor = sensors?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var listening = false
    private var near = false
    private var preferredId: Int? = null

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = applyRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = applyRoute()
    }

    fun monitor(enabled: Boolean) {
        if (enabled == listening) return
        val manager = sensors ?: return
        val detector = sensor ?: return
        if (enabled) {
            listening = manager.registerListener(this, detector, SensorManager.SENSOR_DELAY_NORMAL, main)
            if (listening) audio?.registerAudioDeviceCallback(devices, main)
        } else {
            listening = false
            near = false
            manager.unregisterListener(this)
            audio?.unregisterAudioDeviceCallback(devices)
            applyRoute()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!listening) return
        val distance = event.values.firstOrNull() ?: return
        near = distance >= 0f && distance < event.sensor.maximumRange
        applyRoute()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun applyRoute() {
        val output = if (listening && near && audio?.mode == AudioManager.MODE_NORMAL) {
            val available = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            if (available.any { it.type in ExternalOutputs }) null
            else available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        } else null
        if (output?.id != preferredId) {
            preferredId = output?.id
            prefer(output)
        }
    }

    private companion object {
        val ExternalOutputs = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_HDMI_EARC,
        )
    }
}
