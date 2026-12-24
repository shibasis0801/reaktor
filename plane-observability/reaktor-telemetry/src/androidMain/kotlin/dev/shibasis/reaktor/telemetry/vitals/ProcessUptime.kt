package dev.shibasis.reaktor.telemetry.vitals

import android.os.Build
import android.os.Process
import android.os.SystemClock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

actual fun processUptime(): Duration? {
    if (AndroidVitals.startedForActivity == false) return null
    val started = if (Build.VERSION.SDK_INT >= 33) Process.getStartRequestedElapsedRealtime() else Process.getStartElapsedRealtime()
    return (SystemClock.elapsedRealtime() - started).milliseconds
}
