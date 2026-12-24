package dev.shibasis.reaktor.graph.ui

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class ObservableStack<T>(initialTop: T? = null) {
    private val lock = SynchronizedObject()
    val top = MutableStateFlow(initialTop)
    private val stack = ArrayDeque<T>()

    private val _entries = MutableStateFlow<List<T>>(emptyList())
    val entries: StateFlow<List<T>> = _entries

    private var version = 0

    init {
        initialTop?.let {
            synchronized(lock) {
                stack.add(it)
                _entries.value = listOf(it)
            }
        }
    }

    private fun emitSnapshotLocked() {
        version++
        _entries.value = ArrayList(stack)
    }

    fun push(value: T) {
        synchronized(lock) {
            stack.add(value)
            top.value = value
            emitSnapshotLocked()
        }
    }

    fun replace(value: T) {
        synchronized(lock) {
            if (stack.isNotEmpty()) {
                stack.removeLast()
            }
            stack.add(value)
            top.value = value
            emitSnapshotLocked()
        }
    }

    fun pop(): T? = synchronized(lock) {
        if (stack.isEmpty()) return null

        val removed = stack.removeLast()
        top.value = stack.lastOrNull()
        emitSnapshotLocked()
        removed
    }

    fun clear() {
        synchronized(lock) {
            if (stack.isEmpty()) return

            stack.clear()
            top.value = null
            emitSnapshotLocked()
        }
    }
}
