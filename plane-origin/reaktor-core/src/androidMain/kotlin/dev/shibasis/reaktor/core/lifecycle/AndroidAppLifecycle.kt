package dev.shibasis.reaktor.core.lifecycle

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Android [AppLifecycle] backed by either process-wide [Application.ActivityLifecycleCallbacks]
 * (retaining zero strong [Activity] references and suppressing configuration-change churn) or a
 * scoped AndroidX [Lifecycle] via [DefaultLifecycleObserver].
 */
class AndroidAppLifecycle private constructor(
    private val lifecycleState: AppLifecycleState,
    private val detach: () -> Unit,
) : AppLifecycle {
    override val state: StateFlow<AppPhase> = lifecycleState.state
    override val foregroundEvents: Flow<Unit> = lifecycleState.foregroundEvents

    override fun close() {
        if (!lifecycleState.markClosed()) return
        ignoreFailure(detach)
    }

    companion object {
        operator fun invoke(
            application: Application,
            initialPhase: AppPhase = detectAndroidInitialPhase(),
        ): AndroidAppLifecycle {
            val lifecycleState = AppLifecycleState(initialPhase)
            val tracker = AndroidActivityTracker(lifecycleState)
            val callbacks = ActivityCallbacksBridge(tracker)
            application.registerActivityLifecycleCallbacks(callbacks)
            return AndroidAppLifecycle(lifecycleState) {
                application.unregisterActivityLifecycleCallbacks(callbacks)
            }
        }

        operator fun invoke(activity: ComponentActivity): AndroidAppLifecycle {
            val current = activity.lifecycle.currentState
            val initialPhase = when {
                current.isAtLeast(Lifecycle.State.RESUMED) -> AppPhase.Foreground
                current.isAtLeast(Lifecycle.State.STARTED) -> AppPhase.Inactive
                else -> AppPhase.Foreground
            }
            val lifecycleState = AppLifecycleState(initialPhase)
            val tracker = AndroidActivityTracker(lifecycleState)
            tracker.seed(
                activityId = System.identityHashCode(activity),
                started = current.isAtLeast(Lifecycle.State.STARTED),
                resumed = current.isAtLeast(Lifecycle.State.RESUMED),
            )
            val application = activity.application
            val callbacks = ActivityCallbacksBridge(tracker)
            application.registerActivityLifecycleCallbacks(callbacks)
            return AndroidAppLifecycle(lifecycleState) {
                application.unregisterActivityLifecycleCallbacks(callbacks)
            }
        }

        operator fun invoke(
            lifecycle: Lifecycle,
            initialPhase: AppPhase = lifecycle.currentState.toAppPhase(),
        ): AndroidAppLifecycle {
            val lifecycleState = AppLifecycleState(initialPhase)
            val observer = object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) {
                    lifecycleState.transition(AppPhase.Foreground)
                }

                override fun onPause(owner: LifecycleOwner) {
                    lifecycleState.transition(AppPhase.Inactive)
                }

                override fun onStop(owner: LifecycleOwner) {
                    lifecycleState.transition(AppPhase.Background)
                }
            }
            lifecycle.addObserver(observer)
            return AndroidAppLifecycle(lifecycleState) {
                runOnMainLooper { lifecycle.removeObserver(observer) }
            }
        }

        fun fromContext(context: Context): AppLifecycle = when {
            context is ComponentActivity -> invoke(context)
            context.applicationContext is Application -> invoke(context.applicationContext as Application)
            else -> FakeAppLifecycle(AppPhase.Foreground)
        }
    }
}

internal class AndroidActivityTracker(
    private val lifecycleState: AppLifecycleState,
) {
    private val startedIds = LinkedHashSet<Int>()
    private val resumedIds = LinkedHashSet<Int>()

    fun seed(activityId: Int, started: Boolean, resumed: Boolean) {
        if (started || resumed) startedIds.add(activityId)
        if (resumed) resumedIds.add(activityId)
    }

    fun onStarted(activityId: Int) {
        startedIds.add(activityId)
    }

    fun onResumed(activityId: Int) {
        startedIds.add(activityId)
        resumedIds.add(activityId)
        lifecycleState.transition(AppPhase.Foreground)
    }

    fun onPaused(activityId: Int, changingConfigurations: Boolean) {
        resumedIds.remove(activityId)
        if (!changingConfigurations && resumedIds.isEmpty()) {
            lifecycleState.transition(AppPhase.Inactive)
        }
    }

    fun onStopped(activityId: Int, changingConfigurations: Boolean) {
        startedIds.remove(activityId)
        resumedIds.remove(activityId)
        if (!changingConfigurations && startedIds.isEmpty()) {
            lifecycleState.transition(AppPhase.Background)
        }
    }

    fun onDestroyed(activityId: Int, changingConfigurations: Boolean) {
        startedIds.remove(activityId)
        resumedIds.remove(activityId)
        if (!changingConfigurations && startedIds.isEmpty()) {
            lifecycleState.transition(AppPhase.Background)
        }
    }
}

private class ActivityCallbacksBridge(
    private val tracker: AndroidActivityTracker,
) : Application.ActivityLifecycleCallbacks {
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) {
        tracker.onStarted(System.identityHashCode(activity))
    }

    override fun onActivityResumed(activity: Activity) {
        tracker.onResumed(System.identityHashCode(activity))
    }

    override fun onActivityPaused(activity: Activity) {
        tracker.onPaused(System.identityHashCode(activity), activity.isChangingConfigurations)
    }

    override fun onActivityStopped(activity: Activity) {
        tracker.onStopped(System.identityHashCode(activity), activity.isChangingConfigurations)
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        tracker.onDestroyed(System.identityHashCode(activity), activity.isChangingConfigurations)
    }
}

internal fun detectAndroidInitialPhase(): AppPhase = runCatching {
    val info = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(info)
    if (info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
        AppPhase.Foreground
    } else {
        AppPhase.Background
    }
}.getOrDefault(AppPhase.Foreground)

internal fun Lifecycle.State.toAppPhase(): AppPhase = when {
    isAtLeast(Lifecycle.State.RESUMED) -> AppPhase.Foreground
    isAtLeast(Lifecycle.State.STARTED) -> AppPhase.Inactive
    else -> AppPhase.Background
}

private fun runOnMainLooper(block: () -> Unit) {
    val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
    if (mainLooper == null || Looper.myLooper() == mainLooper) {
        block()
    } else {
        Handler(mainLooper).post { ignoreFailure(block) }
    }
}

private inline fun ignoreFailure(block: () -> Unit) {
    runCatching(block).getOrNull()
}
