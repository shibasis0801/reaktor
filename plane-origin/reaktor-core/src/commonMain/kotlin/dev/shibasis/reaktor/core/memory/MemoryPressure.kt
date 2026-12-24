package dev.shibasis.reaktor.core.memory

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MemoryPressureLevel {
    Normal,
    Moderate,
    Critical,
    Background,
}

class MemoryPressureBus {
    private val _level = MutableStateFlow(MemoryPressureLevel.Normal)
    val level: StateFlow<MemoryPressureLevel> = _level.asStateFlow()

    private val listeners = atomic<List<(MemoryPressureLevel) -> Unit>>(emptyList())

    fun subscribe(listener: (MemoryPressureLevel) -> Unit): AutoCloseable {
        while (true) {
            val current = listeners.value
            if (listeners.compareAndSet(current, current + listener)) break
        }
        val active = atomic(true)
        return AutoCloseable {
            if (!active.compareAndSet(true, false)) return@AutoCloseable
            while (true) {
                val current = listeners.value
                val index = current.indexOfFirst { it === listener }
                if (index < 0) break
                val next = current.toMutableList().apply { removeAt(index) }
                if (listeners.compareAndSet(current, next)) break
            }
        }
    }

    fun dispatch(level: MemoryPressureLevel) {
        _level.value = level
        var firstFailure: Throwable? = null
        for (listener in listeners.value) {
            try {
                listener(level)
            } catch (failure: Throwable) {
                if (firstFailure == null) firstFailure = failure
            }
        }
        onPlatformMemoryPressure(level)
        if (firstFailure != null) throw firstFailure
    }

    fun listenerCount(): Int = listeners.value.size
}

var Feature.MemoryPressure by CreateSlot<MemoryPressureBus>()

object MemoryPressure {
    private val defaultBus = MemoryPressureBus()
    val bus: MemoryPressureBus get() = Feature.MemoryPressure ?: defaultBus

    fun subscribe(listener: (MemoryPressureLevel) -> Unit): AutoCloseable = bus.subscribe(listener)
    fun dispatch(level: MemoryPressureLevel) = bus.dispatch(level)
}

internal expect fun onPlatformMemoryPressure(level: MemoryPressureLevel)
