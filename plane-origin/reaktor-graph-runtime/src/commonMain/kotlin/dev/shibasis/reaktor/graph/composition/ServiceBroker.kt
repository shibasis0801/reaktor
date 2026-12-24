package dev.shibasis.reaktor.graph.composition

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Zero-perturbation service broker modeled after Cordis Section 6.2.
 *
 * Consumers bind to the broker once and never reload when backing providers (for example
 * Kotlin JVM, C++23, Rust or Go implementations) register, shift routing weights, drain
 * in-flight requests, and unload.
 */
class ServiceBroker<S : Any> {
    private val lock = SynchronizedObject()
    private val entries = LinkedHashMap<String, BrokerEntry<S>>()
    private val drainMutex = Mutex()
    private var cursor = 0

    val activeProviderIds: List<String>
        get() = synchronized(lock) { entries.values.filter { it.weight > 0 }.map { it.id } }

    /**
     * Registers a backing provider as a revertible acquisition on [scope].
     * Unloading the provider drains its in-flight calls before removing its entry.
     */
    suspend fun register(
        scope: EffectScope,
        providerId: String,
        service: S,
        weight: Int = 1,
    ): EffectInverse {
        require(weight >= 0) { "Provider weight must be non-negative: $weight" }
        return scope.acquire {
            synchronized(lock) {
                require(providerId !in entries) { "Broker already holds provider '$providerId'" }
                entries[providerId] = BrokerEntry(providerId, service, weight)
            }
            EffectInverse { drainAndRemove(providerId) }
        }
    }

    /**
     * Adjusts a provider's routing weight live with zero dependent reload.
     */
    fun setWeight(providerId: String, weight: Int) {
        require(weight >= 0) { "Provider weight must be non-negative: $weight" }
        synchronized(lock) {
            val entry = requireNotNull(entries[providerId]) { "Unknown broker provider '$providerId'" }
            entry.weight = weight
        }
    }

    /**
     * Dispatches [call] to an active backing provider while tracking in-flight calls for graceful drain.
     */
    suspend fun <R> invoke(call: suspend (S) -> R): R {
        val entry = selectEntry()
        return try {
            call(entry.service)
        } finally {
            releaseEntry(entry)
        }
    }

    private fun selectEntry(): BrokerEntry<S> = synchronized(lock) {
        val eligible = entries.values.filter { !it.draining && it.weight > 0 }
        check(eligible.isNotEmpty()) { "ServiceBroker has no active backing providers" }
        val totalWeight = eligible.sumOf { it.weight }
        val ticket = (cursor++).mod(totalWeight)
        var running = 0
        val chosen = eligible.first { entry ->
            running += entry.weight
            ticket < running
        }
        chosen.inFlight++
        chosen
    }

    private fun releaseEntry(entry: BrokerEntry<S>) {
        val drained = synchronized(lock) {
            entry.inFlight--
            if (entry.draining && entry.inFlight == 0) entry.drained else null
        }
        drained?.complete(Unit)
    }

    private suspend fun drainAndRemove(providerId: String) {
        val signal = drainMutex.withLock {
            synchronized(lock) {
                val entry = entries[providerId] ?: return
                entry.draining = true
                entry.weight = 0
                if (entry.inFlight == 0) {
                    entries.remove(providerId)
                    null
                } else {
                    entry.drained
                }
            }
        }
        if (signal != null) {
            signal.await()
            synchronized(lock) { entries.remove(providerId) }
        }
    }

    private class BrokerEntry<S : Any>(
        val id: String,
        val service: S,
        var weight: Int,
        var inFlight: Int = 0,
        var draining: Boolean = false,
        val drained: CompletableDeferred<Unit> = CompletableDeferred(),
    )
}
