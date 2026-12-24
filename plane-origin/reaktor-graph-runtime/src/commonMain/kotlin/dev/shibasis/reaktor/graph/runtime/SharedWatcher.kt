package dev.shibasis.reaktor.graph.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reference-counted background collector that starts [watch] on the first [retain] and cancels
 * it cleanly when the last retained handle is closed.
 *
 * Replaces duplicated `watchLock` + `watchers++` / `watchers--` boilerplate across interactors.
 */
class SharedWatcher(
    private val scope: CoroutineScope,
    private val watch: suspend () -> Unit,
) {
    private val lock = Mutex()
    private var activeCount = 0
    private var watchJob: Job? = null

    suspend fun retain(): Handle {
        lock.withLock {
            activeCount += 1
            if (activeCount == 1 || watchJob?.isActive != true) {
                try {
                    watchJob = scope.launch { watch() }
                } catch (failure: Throwable) {
                    activeCount = (activeCount - 1).coerceAtLeast(0)
                    throw failure
                }
            }
        }
        return Handle()
    }

    suspend fun isActive(): Boolean = lock.withLock { activeCount > 0 }

    inner class Handle {
        private var released = false

        suspend fun release() {
            withContext(NonCancellable) {
                lock.withLock {
                    if (released) return@withLock
                    released = true
                    activeCount = (activeCount - 1).coerceAtLeast(0)
                    if (activeCount == 0) {
                        watchJob?.cancel()
                        watchJob = null
                    }
                }
            }
        }
    }
}
