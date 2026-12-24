package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.service.kernel.FailureKind
import dev.shibasis.reaktor.service.kernel.ServiceKernel
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class Retry(
    val attempts: Int = 3,
    val backoff: List<Duration> = listOf(400.milliseconds, 1200.milliseconds),
    val retryAfterCap: Duration = 4.seconds,
    val budget: RetryBudget = RetryBudget(),
) : Interceptor {
    init {
        require(attempts >= 1 && backoff.isNotEmpty())
    }

    override val position: Int get() = Position.Retry
    override val sides: Set<Side> get() = ClientSide
    override val families: Set<Family> get() = CallsAndPublishes

    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        val keyed = exchange.operation?.idempotency == Idempotency.Keyed
        val key = exchange.metadata[Metadata.IdempotencyKey]
        while (true) {
            val failure = try {
                return next(exchange).also { budget.succeeded() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: CallFailure) {
                failure
            }
            if (keyed && (key.isNullOrBlank() || exchange.metadata[Metadata.IdempotencyKey] != key)) throw failure
            if (!safeToRepeat(failure, exchange) || exchange.attempt >= attempts) throw failure
            val wait = (failure as? Unavailable)?.retryAfter?.coerceAtMost(retryAfterCap)
                ?: (backoff[(exchange.attempt - 1).coerceAtMost(backoff.lastIndex)] * Random.nextDouble(0.7, 1.3))
            val remaining = exchange.remaining
            if (remaining != null && remaining <= wait) throw failure
            if (!budget.spend()) throw failure
            delay(wait)
            exchange.attempt += 1
        }
    }

    /**
     * Repeating a call must not repeat its effect. An [Unavailable] is repeated only when the
     * server said it never ran the operation, or when the operation is retriable on its own —
     * a 503 from a gateway in front of a destructive write proves nothing about whether it ran.
     * A 501 never changes on a retry, and an [OutcomeUnknown] is repeated only for retriable work.
     * [ServiceKernel.mayRetry] decides.
     */
    private fun safeToRepeat(failure: CallFailure, exchange: Exchange<*, *>): Boolean {
        val notExecuted = (failure as? Unavailable)?.notExecuted == true
        return ServiceKernel.select().mayRetry(failure.kind, failure.status, notExecuted, exchange.retriable)
    }

    private companion object {
        val ClientSide = setOf(Side.Client)
        val CallsAndPublishes = setOf(Family.Call, Family.Publish)
    }
}

private val CallFailure.kind: FailureKind
    get() = when (this) {
        is Rejected -> FailureKind.Rejected
        is Unavailable -> FailureKind.Unavailable
        is OutcomeUnknown -> FailureKind.OutcomeUnknown
        is ContractDrift -> FailureKind.ContractDrift
    }

class RetryBudget(private val tokens: Int = 10, private val refillPerSuccess: Double = 0.1) {
    private val milli = atomic(tokens * 1000)
    private val ceiling = tokens * 1000
    private val refill = (refillPerSuccess * 1000).toInt()

    val available: Double get() = milli.value / 1000.0

    fun spend(): Boolean {
        while (true) {
            val current = milli.value
            if (current < 1000) return false
            if (milli.compareAndSet(current, current - 1000)) return true
        }
    }

    fun succeeded() {
        while (true) {
            val current = milli.value
            if (current >= ceiling) return
            if (milli.compareAndSet(current, minOf(ceiling, current + refill))) return
        }
    }
}
