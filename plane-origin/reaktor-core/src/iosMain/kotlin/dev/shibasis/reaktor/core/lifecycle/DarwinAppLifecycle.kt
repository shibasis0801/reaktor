package dev.shibasis.reaktor.core.lifecycle

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.darwin.NSObjectProtocol

/**
 * iOS [AppLifecycle] backed by [NSNotificationCenter] `UIApplication` notifications.
 *
 * Compatible with iOS 16+ across both SwiftUI and UIKit hosts without requiring Swift shell hooks.
 */
class DarwinAppLifecycle(
    private val notificationCenter: NSNotificationCenter = NSNotificationCenter.defaultCenter,
    initialPhase: AppPhase = currentDarwinAppPhase(),
) : AppLifecycle {
    private val lifecycleState = AppLifecycleState(initialPhase)
    private val observers: List<NSObjectProtocol> = listOf(
        notificationCenter.addObserverForName(
            name = UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _: NSNotification? ->
            lifecycleState.transition(AppPhase.Foreground)
        },
        notificationCenter.addObserverForName(
            name = UIApplicationWillResignActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _: NSNotification? ->
            lifecycleState.transition(AppPhase.Inactive)
        },
        notificationCenter.addObserverForName(
            name = UIApplicationDidEnterBackgroundNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _: NSNotification? ->
            lifecycleState.transition(AppPhase.Background)
        },
    )

    override val state: StateFlow<AppPhase> = lifecycleState.state
    override val foregroundEvents: Flow<Unit> = lifecycleState.foregroundEvents

    override fun close() {
        if (!lifecycleState.markClosed()) return
        observers.forEach(notificationCenter::removeObserver)
    }
}

private fun currentDarwinAppPhase(): AppPhase {
    if (!NSThread.isMainThread) return AppPhase.Foreground
    return when (UIApplication.sharedApplication.applicationState) {
        UIApplicationState.UIApplicationStateActive -> AppPhase.Foreground
        UIApplicationState.UIApplicationStateInactive -> AppPhase.Inactive
        UIApplicationState.UIApplicationStateBackground -> AppPhase.Background
        else -> AppPhase.Foreground
    }
}
