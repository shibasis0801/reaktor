package dev.shibasis.reaktor.core.lifecycle

import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DarwinAppLifecycleTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.AppLifecycle = null
    }

    @Test
    fun defaultConstructorBindsCleanlyAndRegistersFeatureSlot() {
        val lifecycle = DarwinAppLifecycle()
        try {
            Feature.AppLifecycle = lifecycle
            assertSame(lifecycle, Feature.AppLifecycle)
            assertTrue(lifecycle.state.value in AppPhase.entries)
        } finally {
            lifecycle.close()
        }
    }

    @Test
    fun notificationCenterTransitionsPhasesAndEmitsForegroundEvents() = runTest {
        val center = NSNotificationCenter.defaultCenter
        val lifecycle = DarwinAppLifecycle(notificationCenter = center, initialPhase = AppPhase.Foreground)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        try {
            center.postNotificationName(UIApplicationWillResignActiveNotification, null)
            assertEquals(AppPhase.Inactive, lifecycle.state.value)
            assertFalse(lifecycle.isForeground)

            center.postNotificationName(UIApplicationDidEnterBackgroundNotification, null)
            assertEquals(AppPhase.Background, lifecycle.state.value)
            runCurrent()
            assertEquals(0, wakeups.size)

            center.postNotificationName(UIApplicationWillEnterForegroundNotification, null)
            center.postNotificationName(UIApplicationDidBecomeActiveNotification, null)
            runCurrent()
            assertEquals(AppPhase.Foreground, lifecycle.state.value)
            assertTrue(lifecycle.isForeground)
            assertEquals(1, wakeups.size)

            center.postNotificationName(UIApplicationDidBecomeActiveNotification, null)
            runCurrent()
            assertEquals(1, wakeups.size)
        } finally {
            collector.cancel()
            lifecycle.close()
        }
    }

    @Test
    fun closeIsIdempotentAndRemovesObservers() = runTest {
        val center = NSNotificationCenter.defaultCenter
        val lifecycle = DarwinAppLifecycle(notificationCenter = center, initialPhase = AppPhase.Background)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        try {
            lifecycle.close()
            lifecycle.close()

            center.postNotificationName(UIApplicationDidBecomeActiveNotification, null)
            center.postNotificationName(UIApplicationWillResignActiveNotification, null)
            runCurrent()
            assertEquals(AppPhase.Background, lifecycle.state.value)
            assertEquals(0, wakeups.size)
        } finally {
            collector.cancel()
        }
    }
}
