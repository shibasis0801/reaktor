package dev.shibasis.reaktor.telemetry.vitals

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

object AndroidVitals {
    @Volatile var startedForActivity: Boolean? = null
        private set

    fun attach(application: Application) {
        if (startedForActivity != null) return
        startedForActivity = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance ==
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        application.registerActivityLifecycleCallbacks(VisibleWindows)
    }

    private object VisibleWindows : Application.ActivityLifecycleCallbacks {
        private val watches = HashMap<Activity, () -> Unit>()

        override fun onActivityStarted(activity: Activity) {
            watches.remove(activity)?.invoke()
            watches[activity] = activity.window.watchLongFrames(AppPerformance.LongFrame) { AppPerformance.longFrame(it) }
        }

        override fun onActivityStopped(activity: Activity) {
            watches.remove(activity)?.invoke()
        }

        override fun onActivityDestroyed(activity: Activity) {
            watches.remove(activity)?.invoke()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
}

private val frameMetricsThread by lazy { HandlerThread("reaktor-frame-metrics").apply { start() } }

fun Window.watchLongFrames(threshold: Duration, listener: (Duration) -> Unit): () -> Unit {
    val watcher = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION).nanoseconds
        if (total >= threshold && metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) listener(total)
    }
    addOnFrameMetricsAvailableListener(watcher, Handler(frameMetricsThread.looper))
    return { removeOnFrameMetricsAvailableListener(watcher) }
}
