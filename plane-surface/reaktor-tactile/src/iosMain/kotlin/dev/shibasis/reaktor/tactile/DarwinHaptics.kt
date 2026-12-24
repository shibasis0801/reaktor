package dev.shibasis.reaktor.tactile

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSTimer
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UINotificationFeedbackGenerator
import platform.UIKit.UINotificationFeedbackType
import platform.UIKit.UISelectionFeedbackGenerator

/**
 * Plays [HapticPattern]s through the Taptic Engine.
 *
 * Uses UIKit's semantic generators rather than driving Core Haptics directly. Apple tunes these per
 * device and per accessibility setting, so a "success" feels like every other success on the phone
 * — which is the point of feedback the user is not looking at.
 *
 * [available] is true wherever UIKit is: the generators are safe no-ops on hardware without a
 * Taptic Engine, so claiming otherwise would just add a branch that never helps.
 *
 * [HapticPattern.Alarm] is the exception to the semantic rule, because UIKit has no three-second
 * feedback type to borrow — it is played as a train of heavy impacts on a timer. Core Haptics
 * could express it as one continuous event, at the cost of an engine to start, keep alive and
 * restart after every interruption, for a pattern the app plays once per rest period.
 */
@OptIn(ExperimentalForeignApi::class)
class DarwinHaptics : HapticsAdapter<Unit>(Unit) {
    private val notification = UINotificationFeedbackGenerator()
    private val impact = UIImpactFeedbackGenerator(style = UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
    private val heavy = UIImpactFeedbackGenerator(style = UIImpactFeedbackStyle.UIImpactFeedbackStyleHeavy)
    private val selection = UISelectionFeedbackGenerator()
    private val threshold = UIImpactFeedbackGenerator(style = UIImpactFeedbackStyle.UIImpactFeedbackStyleRigid)

    override val available: Boolean get() = true

    override fun prepare(pattern: HapticPattern) {
        if (pattern != HapticPattern.Alarm && UIAccessibilityIsReduceMotionEnabled()) return
        runCatching {
            when (pattern) {
                HapticPattern.Tap -> impact.prepare()
                HapticPattern.Selection -> selection.prepare()
                HapticPattern.Threshold -> threshold.prepare()
                HapticPattern.Success, HapticPattern.Warning, HapticPattern.Alert -> notification.prepare()
                HapticPattern.Alarm -> heavy.prepare()
            }
        }
    }

    override fun play(pattern: HapticPattern) {
        if (pattern != HapticPattern.Alarm && UIAccessibilityIsReduceMotionEnabled()) return
        runCatching {
            when (pattern) {
                HapticPattern.Tap -> {
                    impact.impactOccurred()
                    impact.prepare()
                }
                HapticPattern.Selection -> {
                    selection.selectionChanged()
                    selection.prepare()
                }
                HapticPattern.Threshold -> {
                    threshold.impactOccurred()
                    threshold.prepare()
                }
                HapticPattern.Success -> {
                    notification.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeSuccess)
                    notification.prepare()
                }
                HapticPattern.Warning -> {
                    notification.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeWarning)
                    notification.prepare()
                }
                HapticPattern.Alert -> {
                    notification.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeError)
                    notification.prepare()
                }
                HapticPattern.Alarm -> playAlarm()
            }
        }
    }

    /**
     * Heavy impacts every [ALARM_INTERVAL_SECONDS] until [ALARM_DURATION_SECONDS] have passed.
     *
     * The timer holds the only reference to itself that matters, and invalidates from inside its
     * own block once the count is spent, so nothing outside has to remember to stop it.
     */
    private fun playAlarm() {
        heavy.prepare()
        var remaining = ALARM_PULSES
        heavy.impactOccurred()
        remaining -= 1
        if (remaining <= 0) return
        NSTimer.scheduledTimerWithTimeInterval(ALARM_INTERVAL_SECONDS, repeats = true) { timer ->
            heavy.impactOccurred()
            remaining -= 1
            if (remaining <= 0) timer?.invalidate()
        }
    }

    private companion object {
        /** How long the alarm lasts, in seconds. Long enough to cross a gym floor. */
        const val ALARM_DURATION_SECONDS = 3.0
        const val ALARM_INTERVAL_SECONDS = 0.2
        const val ALARM_PULSES = (ALARM_DURATION_SECONDS / ALARM_INTERVAL_SECONDS).toInt()
    }
}
