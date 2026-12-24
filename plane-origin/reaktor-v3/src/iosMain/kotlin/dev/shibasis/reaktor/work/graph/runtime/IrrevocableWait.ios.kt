@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.work.graph.runtime

import kotlinx.coroutines.CompletableDeferred
import platform.Foundation.NSCondition

internal actual fun CompletableDeferred<Unit>.awaitIrrevocableTurn() {
    val ready = NSCondition()
    invokeOnCompletion {
        ready.lock()
        try {
            ready.signal()
        } finally {
            ready.unlock()
        }
    }
    ready.lock()
    try {
        while (!isCompleted) ready.wait()
    } finally {
        ready.unlock()
    }
}
