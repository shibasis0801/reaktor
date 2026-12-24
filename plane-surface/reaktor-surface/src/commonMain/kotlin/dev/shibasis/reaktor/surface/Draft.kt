package dev.shibasis.reaktor.surface

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

data class Edit<T>(val revision: Long, val value: T)

class Draft<T>(initial: T) {
    private val state = MutableStateFlow(Edit(0L, initial))
    val edits: StateFlow<Edit<T>> = state.asStateFlow()

    fun publish(value: T): Edit<T> = state.updateAndGet { Edit(it.revision + 1, value) }

    fun replace(base: Long, value: T): Boolean {
        while (true) {
            val current = state.value
            if (current.revision != base) return false
            if (state.compareAndSet(current, Edit(base + 1, value))) return true
        }
    }
}
