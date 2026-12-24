package dev.shibasis.reaktor.work.graph.runtime

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.Semaphore

internal actual fun CompletableDeferred<Unit>.awaitIrrevocableTurn() {
    val ready = Semaphore(0)
    invokeOnCompletion { ready.release() }
    ready.acquireUninterruptibly()
}
