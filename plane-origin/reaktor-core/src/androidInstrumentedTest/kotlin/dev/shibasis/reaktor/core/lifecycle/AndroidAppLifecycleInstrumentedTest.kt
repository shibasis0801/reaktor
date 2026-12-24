package dev.shibasis.reaktor.core.lifecycle

import android.app.Application
import android.app.Instrumentation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.platform.app.InstrumentationRegistry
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
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidAppLifecycleInstrumentedTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.AppLifecycle = null
    }

    @Test
    fun applicationConstructorAndFromContextBindCleanlyOnAndroidOs() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val application = context.applicationContext as Application

        val fromApplication = AndroidAppLifecycle(application)
        try {
            Feature.AppLifecycle = fromApplication
            assertSame(fromApplication, Feature.AppLifecycle)
            assertTrue(fromApplication.state.value in AppPhase.entries)
        } finally {
            fromApplication.close()
            fromApplication.close()
        }

        val fromContext = AndroidAppLifecycle.fromContext(context)
        try {
            assertIs<AndroidAppLifecycle>(fromContext)
            assertTrue(fromContext.state.value in AppPhase.entries)
        } finally {
            fromContext.close()
            fromContext.close()
        }
    }

    @Test
    fun lifecycleRegistryTransitionsPhasesAndEmitsForegroundEvents() = runTest {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val (owner, lifecycle) = createObservedLifecycle(instrumentation)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        try {
            assertEquals(AppPhase.Background, lifecycle.state.value)
            assertEquals(1, readObserverCount(instrumentation, owner))

            dispatchEvents(
                instrumentation,
                owner,
                Lifecycle.Event.ON_CREATE,
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME,
            )
            runCurrent()
            assertEquals(AppPhase.Foreground, lifecycle.state.value)
            assertTrue(lifecycle.isForeground)
            assertEquals(1, wakeups.size)

            dispatchEvents(instrumentation, owner, Lifecycle.Event.ON_PAUSE)
            assertEquals(AppPhase.Inactive, lifecycle.state.value)
            assertFalse(lifecycle.isForeground)

            dispatchEvents(instrumentation, owner, Lifecycle.Event.ON_STOP)
            assertEquals(AppPhase.Background, lifecycle.state.value)

            dispatchEvents(instrumentation, owner, Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)
            runCurrent()
            assertEquals(AppPhase.Foreground, lifecycle.state.value)
            assertEquals(2, wakeups.size)
        } finally {
            collector.cancel()
            instrumentation.runOnMainSync { lifecycle.close() }
        }
    }

    @Test
    fun lifecycleRegistryCloseIsIdempotentAndDetachesObserver() = runTest {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val (owner, lifecycle) = createObservedLifecycle(instrumentation)
        val wakeups = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycle.foregroundEvents.collect { wakeups += it }
        }

        try {
            dispatchEvents(
                instrumentation,
                owner,
                Lifecycle.Event.ON_CREATE,
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME,
            )
            runCurrent()
            assertEquals(1, wakeups.size)

            instrumentation.runOnMainSync {
                lifecycle.close()
                lifecycle.close()
            }
            assertEquals(0, readObserverCount(instrumentation, owner))

            dispatchEvents(
                instrumentation,
                owner,
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME,
            )
            runCurrent()
            assertEquals(AppPhase.Foreground, lifecycle.state.value)
            assertEquals(1, wakeups.size)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun lifecycleRegistryCloseFromBackgroundThreadDetachesObserver() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val (owner, lifecycle) = createObservedLifecycle(instrumentation)
        assertEquals(1, readObserverCount(instrumentation, owner))

        lifecycle.close()
        lifecycle.close()
        instrumentation.waitForIdleSync()

        assertEquals(0, readObserverCount(instrumentation, owner))
    }

    private fun readObserverCount(
        instrumentation: Instrumentation,
        owner: TestLifecycleOwner,
    ): Int {
        var count = -1
        instrumentation.runOnMainSync {
            count = owner.registry.observerCount
        }
        return count
    }

    private fun createObservedLifecycle(
        instrumentation: Instrumentation,
    ): Pair<TestLifecycleOwner, AndroidAppLifecycle> {
        lateinit var owner: TestLifecycleOwner
        lateinit var lifecycle: AndroidAppLifecycle
        instrumentation.runOnMainSync {
            owner = TestLifecycleOwner()
            lifecycle = AndroidAppLifecycle(owner.lifecycle)
        }
        return owner to lifecycle
    }

    private fun dispatchEvents(
        instrumentation: Instrumentation,
        owner: TestLifecycleOwner,
        vararg events: Lifecycle.Event,
    ) {
        instrumentation.runOnMainSync {
            events.forEach(owner.registry::handleLifecycleEvent)
        }
    }

    private class TestLifecycleOwner : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry(this)

        override val lifecycle: Lifecycle
            get() = registry
    }
}
