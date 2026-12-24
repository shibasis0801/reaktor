package dev.shibasis.reaktor.core.memory

import dev.shibasis.reaktor.core.framework.Feature
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class MemoryPressureTest {
    @AfterTest
    fun resetFeatureSlot() {
        Feature.MemoryPressure = null
    }

    @Test
    fun dispatchesToActiveSubscribersAndStopsAfterClose() {
        val bus = MemoryPressureBus()
        val seen = mutableListOf<MemoryPressureLevel>()
        val subscription = bus.subscribe { seen += it }

        bus.dispatch(MemoryPressureLevel.Moderate)
        bus.dispatch(MemoryPressureLevel.Critical)
        assertEquals(MemoryPressureLevel.Critical, bus.level.value)
        assertEquals(listOf(MemoryPressureLevel.Moderate, MemoryPressureLevel.Critical), seen)

        subscription.close()
        subscription.close()
        assertEquals(0, bus.listenerCount())
        bus.dispatch(MemoryPressureLevel.Background)
        assertEquals(listOf(MemoryPressureLevel.Moderate, MemoryPressureLevel.Critical), seen)
    }

    @Test
    fun invokesRemainingSubscribersEvenWhenOneThrows() {
        val bus = MemoryPressureBus()
        val seen = mutableListOf<MemoryPressureLevel>()
        bus.subscribe { error("first failed") }
        bus.subscribe { seen += it }

        assertFailsWith<IllegalStateException> {
            bus.dispatch(MemoryPressureLevel.Critical)
        }
        assertEquals(listOf(MemoryPressureLevel.Critical), seen)
    }

    @Test
    fun featureSlotOverridesDefaultBus() {
        val isolated = MemoryPressureBus()
        Feature.MemoryPressure = isolated
        assertSame(isolated, MemoryPressure.bus)
    }
}
