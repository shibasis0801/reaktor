package dev.shibasis.reaktor.core.lifecycle

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class JvmAppLifecycleTest {
    @Test
    fun defaultsToForegroundInHeadlessRuntimeAndSupportsManualTransitions() = runTest {
        val lifecycle = JvmAppLifecycle()
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertFalse(lifecycle.transition(AppPhase.Foreground))

        assertTrue(lifecycle.transition(AppPhase.Inactive))
        assertEquals(AppPhase.Inactive, lifecycle.state.value)
        assertTrue(lifecycle.transition(AppPhase.Background))
        assertEquals(AppPhase.Background, lifecycle.state.value)
        assertTrue(lifecycle.transition(AppPhase.Foreground))
        runCurrent()
        assertEquals(1, wakeups.size)

        val desktopHandle = lifecycle.attachDesktopEvents()
        desktopHandle.close()
        lifecycle.close()
        lifecycle.close()

        assertFalse(lifecycle.transition(AppPhase.Background))
        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        collector.cancel()
    }
}
