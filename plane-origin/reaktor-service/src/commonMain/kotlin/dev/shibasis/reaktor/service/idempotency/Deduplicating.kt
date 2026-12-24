package dev.shibasis.reaktor.service.idempotency

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.time.Clock
import dev.shibasis.reaktor.core.time.SystemClock
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Family
import dev.shibasis.reaktor.service.contract.Idempotency
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Metadata
import dev.shibasis.reaktor.service.contract.Next
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Position
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Side
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.stream.authorize
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Single-flight server ledger. The retention window starts at settlement. Neither capacity pressure
 * nor the clock may evict an in-flight effect. Only a proven pre-execution refusal frees a key early.
 */
class Deduplicating(
    private val ttl: Duration = 24.hours,
    private val capacity: Int = 10_000,
    private val clock: Clock = SystemClock,
    private val scope: (Exchange<*, *>) -> String = { it.trustedSession.orEmpty() },
) : Interceptor {
    init {
        require(ttl.inWholeMilliseconds > 0 && capacity > 0)
    }

    private data class Key(val operation: String, val principal: String?, val scope: String, val key: String)

    private class Entry(val fingerprint: ByteString) {
        val answer = CompletableDeferred<Result<Any?>>()
        var settled: Long? = null
    }

    private val lock = SynchronizedObject()
    private val entries = mutableMapOf<Key, Entry>()

    override val position: Int get() = Position.Application + 1
    override val sides: Set<Side> = setOf(Side.Server)
    override val families: Set<Family> = setOf(Family.Call)

    val size: Int get() = synchronized(lock) { entries.size }

    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        val operation = exchange.operation
        if (operation?.idempotency != Idempotency.Keyed || exchange.deduplicated) return next(exchange)
        exchange.authorize()
        val token = exchange.metadata[Metadata.IdempotencyKey]
        if (token.isNullOrBlank() || token.length > 256 || token.any { it.isISOControl() }) {
            throw Rejected(400, "A valid idempotency key is required for ${exchange.subject}")
        }
        val key = Key(operation.id, exchange.principal?.id, scope(exchange), token)
        val fingerprint = json.encodeToString(operation.request, exchange.request).encodeUtf8().sha256()
        val (entry, owner) = claim(key, fingerprint)
        if (!owner) return replay(entry)
        exchange.deduplicated = true
        return try {
            next(exchange).also { settle(key, entry, Result.success(it)) }
        } catch (failure: Throwable) {
            val remembered = when {
                failure is Rejected -> failure
                failure is Unavailable && failure.notExecuted -> failure
                else -> OutcomeUnknown("No confirmed result for ${exchange.subject} under this key")
            }
            settle(key, entry, Result.failure(remembered))
            throw failure
        } finally {
            exchange.deduplicated = false
        }
    }

    private fun claim(key: Key, fingerprint: ByteString): Pair<Entry, Boolean> = synchronized(lock) {
        val now = clock.nowMillis()
        fun Entry.expired() = settled?.let { now - it >= ttl.inWholeMilliseconds } == true
        entries[key]?.takeUnless { it.expired() }?.let {
            if (it.fingerprint != fingerprint) throw Rejected(409, "Key already bound to another request")
            return it to false
        }
        if (entries.size >= capacity) entries.entries.removeAll { it.value.expired() }
        if (entries.size >= capacity) throw Unavailable("Idempotency ledger full", 503, notExecuted = true)
        val fresh = Entry(fingerprint)
        entries[key] = fresh
        fresh to true
    }

    private fun settle(key: Key, entry: Entry, answer: Result<Any?>) {
        synchronized(lock) {
            val failure = answer.exceptionOrNull()
            if (failure is Unavailable && failure.notExecuted) entries.remove(key)
            else entry.settled = clock.nowMillis()
        }
        entry.answer.complete(answer)
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <R> replay(entry: Entry): R = entry.answer.await().getOrThrow() as R
}
