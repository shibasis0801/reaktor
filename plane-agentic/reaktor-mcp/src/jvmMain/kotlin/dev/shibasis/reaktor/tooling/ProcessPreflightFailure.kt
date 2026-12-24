package dev.shibasis.reaktor.tooling

import kotlinx.coroutines.CancellationException
import kotlin.time.TimeSource

class ProcessPreflightFailure private constructor(
    private val summary: String,
    cause: Exception,
) : IllegalStateException("$summary. ${cause.message ?: cause.javaClass.simpleName}", cause) {
    internal val receiptMessage: String get() =
        listOfNotNull(summary, (cause as? ProcessPreflightFailure)?.receiptMessage).joinToString(". ")

    companion object {
        fun <T> during(step: String, block: () -> T): T {
            val started = TimeSource.Monotonic.markNow()
            return try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw ProcessPreflightFailure("$step failed after ${started.elapsedNow().inWholeMilliseconds} ms", failure)
            }
        }
    }
}
