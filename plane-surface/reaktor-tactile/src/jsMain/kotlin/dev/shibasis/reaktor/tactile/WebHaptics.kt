package dev.shibasis.reaktor.tactile

class WebHaptics internal constructor(private val scope: dynamic) : HapticsAdapter<Unit>(Unit) {
    constructor() : this(js("globalThis"))

    override val available: Boolean
        get() = runCatching { vibrates() && matches("(pointer: coarse)") }.getOrDefault(false)

    override fun play(pattern: HapticPattern) {
        runCatching {
            if (!available || !activated()) return
            if (pattern != HapticPattern.Alarm && matches("(prefers-reduced-motion: reduce)")) return
            scope.navigator.vibrate(pulses(pattern))
        }
    }

    private fun vibrates(): Boolean = jsTypeOf(scope.navigator?.vibrate) == "function"

    private fun matches(query: String): Boolean =
        jsTypeOf(scope.matchMedia) == "function" && scope.matchMedia(query)?.matches == true

    private fun activated(): Boolean {
        val activation = scope.navigator.userActivation
        return activation == null || activation.hasBeenActive == true
    }

    private fun pulses(pattern: HapticPattern): Array<Int> = when (pattern) {
        HapticPattern.Tap -> arrayOf(16)
        HapticPattern.Selection -> arrayOf(12)
        HapticPattern.Threshold -> arrayOf(28)
        HapticPattern.Success -> arrayOf(45, 90, 90)
        HapticPattern.Warning -> arrayOf(25, 65, 25)
        HapticPattern.Alert -> arrayOf(70, 60, 70, 60, 70)
        HapticPattern.Alarm -> arrayOf(400, 200, 400, 200, 400, 200, 400, 200, 400)
    }
}
