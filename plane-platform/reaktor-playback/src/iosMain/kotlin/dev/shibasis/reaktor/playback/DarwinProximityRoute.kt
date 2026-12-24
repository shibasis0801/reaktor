package dev.shibasis.reaktor.playback

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetoothA2DP
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionModeSpokenAudio
import platform.AVFAudio.AVAudioSessionPortBuiltInReceiver
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRouteSharingPolicyDefault
import platform.AVFAudio.AVAudioSessionRouteSharingPolicyLongFormAudio
import platform.AVFAudio.currentRoute
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState
import platform.UIKit.UIDevice
import platform.UIKit.UIUserInterfaceIdiomPhone

@OptIn(ExperimentalForeignApi::class)
internal class DarwinProximityRoute {
    private val device = UIDevice.currentDevice
    private var monitoring = false
    private var ownsMonitor = false
    private var receiver = false

    fun update(enabled: Boolean) {
        if (!enabled && !monitoring && !receiver) return
        val active = enabled && device.userInterfaceIdiom == UIUserInterfaceIdiomPhone &&
            UIApplication.sharedApplication.applicationState != UIApplicationState.UIApplicationStateBackground
        if (active && !monitoring) {
            ownsMonitor = !device.proximityMonitoringEnabled
            if (ownsMonitor) device.proximityMonitoringEnabled = true
            monitoring = true
        } else if (!active && monitoring) {
            monitoring = false
            if (ownsMonitor) device.proximityMonitoringEnabled = false
            ownsMonitor = false
        }
        if (!active && !receiver) return

        val session = AVAudioSession.sharedInstance()
        val outputs = session.currentRoute.outputs.filterIsInstance<AVAudioSessionPortDescription>()
        val builtIn = outputs.isNotEmpty() && outputs.all {
            it.portType == AVAudioSessionPortBuiltInReceiver || it.portType == AVAudioSessionPortBuiltInSpeaker
        }
        if (receiver && session.category != AVAudioSessionCategoryPlayAndRecord) receiver = false
        val near = active && device.proximityState && builtIn
        if (near && !receiver && session.category == AVAudioSessionCategoryPlayback) {
            receiver = session.setCategory(
                AVAudioSessionCategoryPlayAndRecord,
                mode = AVAudioSessionModeDefault,
                routeSharingPolicy = AVAudioSessionRouteSharingPolicyDefault,
                options = AVAudioSessionCategoryOptionAllowBluetoothA2DP,
                error = null,
            )
        } else if (!near && receiver) {
            if (session.setSpokenPlaybackCategory()) receiver = false
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun AVAudioSession.setSpokenPlaybackCategory(): Boolean =
    setCategory(
        AVAudioSessionCategoryPlayback,
        mode = AVAudioSessionModeSpokenAudio,
        routeSharingPolicy = AVAudioSessionRouteSharingPolicyLongFormAudio,
        options = 0u,
        error = null,
    )
