package dev.shibasis.reaktor.work.graph.runtime

import kotlinx.coroutines.CompletableDeferred

internal actual fun CompletableDeferred<Unit>.awaitIrrevocableTurn() {
    check(isCompleted) { "Synchronous admission cannot wait on the JavaScript event loop" }
}
