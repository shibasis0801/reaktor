package dev.shibasis.reaktor.core.lifecycle

import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppLifecycleTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.AppLifecycle = null
    }

    @Test
    fun emitsForegroundEventOnlyOnTransitionsIntoForegroundAndSuppressesDuplicates() = runTest {
        val lifecycle = FakeAppLifecycle(AppPhase.Foreground)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertTrue(lifecycle.isForeground)
        assertFalse(lifecycle.enterForeground())
        runCurrent()
        assertEquals(0, wakeups.size)

        assertTrue(lifecycle.enterInactive())
        assertEquals(AppPhase.Inactive, lifecycle.state.value)
        assertFalse(lifecycle.isForeground)
        assertFalse(lifecycle.enterInactive())

        assertTrue(lifecycle.enterBackground())
        assertEquals(AppPhase.Background, lifecycle.state.value)
        assertFalse(lifecycle.enterBackground())
        runCurrent()
        assertEquals(0, wakeups.size)

        assertTrue(lifecycle.enterForeground())
        runCurrent()
        assertEquals(AppPhase.Foreground, lifecycle.state.value)
        assertEquals(1, wakeups.size)

        assertFalse(lifecycle.enterForeground())
        runCurrent()
        assertEquals(1, wakeups.size)

        assertTrue(lifecycle.enterInactive())
        assertTrue(lifecycle.enterForeground())
        runCurrent()
        assertEquals(2, wakeups.size)

        collector.cancel()
    }

    @Test
    fun closeIsIdempotentAndSuppressesSubsequentTransitions() = runTest {
        val lifecycle = FakeAppLifecycle(AppPhase.Background)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        assertFalse(lifecycle.closed)
        lifecycle.close()
        lifecycle.close()
        assertTrue(lifecycle.closed)

        assertFalse(lifecycle.enterForeground())
        runCurrent()
        assertEquals(AppPhase.Background, lifecycle.state.value)
        assertEquals(0, wakeups.size)

        collector.cancel()
    }

    @Test
    fun featureSlotStoresAndClearsAppLifecycle() {
        val fake = FakeAppLifecycle(AppPhase.Inactive)
        Feature.AppLifecycle = fake
        assertSame(fake, Feature.AppLifecycle)
        assertEquals(AppPhase.Inactive, Feature.AppLifecycle?.state?.value)
    }
}
