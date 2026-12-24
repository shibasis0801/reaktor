package dev.shibasis.reaktor.graph.runtime

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keyed single-flight guard preventing duplicate concurrent submissions for the same action key.
 *
 * Replaces ad-hoc `saving.current` / `submitting` boolean flags and returns `null` if an action
 * for [key] is already in flight.
 */
class SingleFlightGate {
    private val lock = Mutex()
    private val inFlight = LinkedHashSet<String>()

    suspend fun <T> runIfIdle(
        key: String,
        action: suspend () -> T,
    ): T? {
        val acquired = lock.withLock { inFlight.add(key) }
        if (!acquired) return null
        return try {
            action()
        } finally {
            withContext(NonCancellable) {
                lock.withLock { inFlight.remove(key) }
            }
        }
    }

    suspend fun isBusy(key: String): Boolean = lock.withLock { key in inFlight }
}

/**
 * Executes an optimistic update: applies [optimistic], commits via [commit] without swallowing
 * cancellation, and runs [revert] if [commit] fails.
 */
suspend fun <T> runOptimistic(
    optimistic: () -> Unit,
    commit: suspend () -> T,
    revert: (Throwable) -> Unit,
): Result<T> {
    optimistic()
    return runCatchingCancellable { commit() }.onFailure(revert)
}
