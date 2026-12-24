package dev.shibasis.reaktor.io.network.websocket

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.delay
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

interface ReconnectionStrategy {
    suspend fun shouldReconnect(throwable: Throwable? = null, closeReason: CloseReason? = null): Boolean
    suspend fun wait()
    fun reset()
}

class ExponentialBackoffStrategy(
    val minDelay: Duration = 1.seconds,
    val maxDelay: Duration = 10.seconds,
    val growFactor: Double = 1.3,
    val maxRetries: Int = Int.MAX_VALUE,
    val jitter: Duration = 3.seconds,
    val refusalCap: Duration = 5.minutes,
) : ReconnectionStrategy {
    init {
        require(!minDelay.isNegative() && minDelay.isFinite()) {
            "minDelay must be finite and non-negative, got $minDelay"
        }
        require(!maxDelay.isNegative() && maxDelay.isFinite() && maxDelay >= minDelay) {
            "maxDelay must be finite and >= minDelay ($minDelay), got $maxDelay"
        }
        require(growFactor.isFinite() && growFactor >= 1.0) {
            "growFactor must be finite and >= 1.0, got $growFactor"
        }
        require(maxRetries >= 0) { "maxRetries must be non-negative, got $maxRetries" }
        require(!jitter.isNegative() && jitter.isFinite()) {
            "jitter must be finite and non-negative, got $jitter"
        }
        require(!refusalCap.isNegative() && refusalCap.isFinite()) {
            "refusalCap must be finite and non-negative, got $refusalCap"
        }
    }

    private var waitTime = minDelay
    private var retries = 0
    private var refusals = 0

    override suspend fun shouldReconnect(throwable: Throwable?, closeReason: CloseReason?): Boolean {
        val reason = closeReason?.knownReason
        if (reason == CloseReason.Codes.NORMAL || reason == CloseReason.Codes.VIOLATED_POLICY) return false
        refusals = if (throwable is SocketRefused) (refusals + 1).coerceAtMost(MAX_REFUSAL_STREAK) else 0
        waitTime = if (refusals > 1) refusalDelay(refusals) else boundedGrow(waitTime)
        if (retries < Int.MAX_VALUE) retries++
        return retries < maxRetries
    }

    internal val currentDelay: Duration get() = waitTime

    internal fun refusalDelay(refusal: Int): Duration {
        if (maxDelay == Duration.ZERO || refusalCap == Duration.ZERO) return Duration.ZERO
        if (maxDelay >= refusalCap) return refusalCap
        val exponent = (refusal - 2).coerceIn(0, MAX_REFUSAL_EXPONENT)
        val scaled = maxDelay * 2.0.pow(exponent)
        return if (scaled.isInfinite() || scaled > refusalCap) refusalCap else scaled
    }

    private fun boundedGrow(current: Duration): Duration {
        val next = current * growFactor
        return if (next.isInfinite() || next > maxDelay) maxDelay else next
    }

    override suspend fun wait() {
        val spread = jitter.inWholeMilliseconds
        delay(waitTime + (if (spread > 0) Random.nextLong(spread) else 0).milliseconds)
    }

    override fun reset() {
        retries = 0
        refusals = 0
        waitTime = minDelay
    }

    private companion object {
        const val MAX_REFUSAL_EXPONENT = 30
        const val MAX_REFUSAL_STREAK = 1_000_000
    }
}

class SocketRefused(
    val status: Int,
    cause: Throwable,
) : Exception("The server refused the socket with HTTP $status", cause) {
    companion object {
        private val StatusPatterns = listOf(
            Regex("""expected status code 101 but was (\d{3})""", RegexOption.IGNORE_CASE),
            Regex("""expected http 101 response but was ['"]?(\d{3})""", RegexOption.IGNORE_CASE),
            Regex("""unexpected server response[:\s]+(\d{3})""", RegexOption.IGNORE_CASE),
            Regex("""(?:http|status(?:\s+code)?)[=:\s]+(\d{3})""", RegexOption.IGNORE_CASE),
            Regex("""\b(401)\s+unauthorized\b""", RegexOption.IGNORE_CASE),
            Regex("""\b(403)\s+forbidden\b""", RegexOption.IGNORE_CASE),
        )

        fun of(failure: Exception): Exception {
            if (failure is SocketRefused) return failure
            val status = extractRefusalStatus(failure) ?: return failure
            return SocketRefused(status, failure)
        }

        private fun extractRefusalStatus(failure: Throwable): Int? {
            var current: Throwable? = failure
            repeat(4) {
                val message = current?.message.orEmpty()
                for (pattern in StatusPatterns) {
                    val code = pattern.find(message)?.groupValues?.get(1)?.toIntOrNull()
                    if (code == 401 || code == 403) return code
                }
                current = current?.cause
            }
            return null
        }
    }
}
