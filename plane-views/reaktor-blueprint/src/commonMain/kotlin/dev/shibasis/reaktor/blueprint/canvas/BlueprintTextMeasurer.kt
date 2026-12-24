package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.runtime.RememberObserver
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Share body measurement across call sites in one graphics context. The last forgotten (or abandoned)
 * composition releases the entry. A background batch owns a separate resolver and never uses this pool.
 */
internal object BlueprintTextMeasurer {
    private val lock = SynchronizedObject()
    private val entries = mutableMapOf<List<Any?>, Entry>()

    private class Entry(val painter: BlueprintPainter, var references: Int = 0)

    fun acquire(key: List<Any?>, create: () -> BlueprintPainter): Lease = synchronized(lock) {
        val entry = entries.getOrPut(key) { Entry(create()) }
        entry.references++
        Lease(key, entry.painter)
    }

    class Lease internal constructor(
        private val key: List<Any?>,
        val painter: BlueprintPainter,
    ) : RememberObserver {
        override fun onRemembered() = Unit
        override fun onAbandoned() = onForgotten()

        override fun onForgotten() {
            synchronized(lock) {
                val entry = entries.getValue(key)
                entry.references--
                if (entry.references == 0) {
                    entries.remove(key)
                    entry.painter.release()
                }
            }
        }
    }
}
