package dev.shibasis.reaktor.core.lifecycle

import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidAppLifecycleTest {
    @Test
    fun activityTrackerHandlesColdStartBackgroundReturnAndRotation() = runTest {
        val state = AppLifecycleState(AppPhase.Foreground)
        val tracker = AndroidActivityTracker(state)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            state.foregroundEvents.collect { wakeups += it }
        }

        tracker.onStarted(1)
        tracker.onResumed(1)
        runCurrent()
        assertEquals(AppPhase.Foreground, state.state.value)
        assertEquals(0, wakeups.size)

        tracker.onPaused(1, changingConfigurations = true)
        tracker.onStopped(1, changingConfigurations = true)
        tracker.onDestroyed(1, changingConfigurations = true)
        tracker.onStarted(2)
        tracker.onResumed(2)
        runCurrent()
        assertEquals(AppPhase.Foreground, state.state.value)
        assertEquals(0, wakeups.size)

        tracker.onPaused(2, changingConfigurations = false)
        assertEquals(AppPhase.Inactive, state.state.value)
        tracker.onStopped(2, changingConfigurations = false)
        assertEquals(AppPhase.Background, state.state.value)

        tracker.onStarted(2)
        tracker.onResumed(2)
        runCurrent()
        assertEquals(AppPhase.Foreground, state.state.value)
        assertEquals(1, wakeups.size)

        collector.cancel()
    }

    @Test
    fun activityTrackerRetainsForegroundAcrossMultiActivityHandoff() {
        val state = AppLifecycleState(AppPhase.Foreground)
        val tracker = AndroidActivityTracker(state)
        tracker.seed(activityId = 10, started = true, resumed = true)

        tracker.onPaused(10, changingConfigurations = false)
        assertEquals(AppPhase.Inactive, state.state.value)

        tracker.onStarted(20)
        tracker.onResumed(20)
        assertEquals(AppPhase.Foreground, state.state.value)

        tracker.onStopped(10, changingConfigurations = false)
        assertEquals(AppPhase.Foreground, state.state.value)

        tracker.onPaused(20, changingConfigurations = false)
        tracker.onStopped(20, changingConfigurations = false)
        assertEquals(AppPhase.Background, state.state.value)
    }

    @Test
    fun mapsAndroidxLifecycleStatesToAppPhases() {
        assertEquals(AppPhase.Foreground, Lifecycle.State.RESUMED.toAppPhase())
        assertEquals(AppPhase.Inactive, Lifecycle.State.STARTED.toAppPhase())
        assertEquals(AppPhase.Background, Lifecycle.State.CREATED.toAppPhase())
        assertEquals(AppPhase.Background, Lifecycle.State.INITIALIZED.toAppPhase())
        assertEquals(AppPhase.Background, Lifecycle.State.DESTROYED.toAppPhase())
    }
}
