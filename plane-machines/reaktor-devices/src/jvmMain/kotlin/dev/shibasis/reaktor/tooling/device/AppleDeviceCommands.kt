package dev.shibasis.reaktor.tooling.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.TimeUnit

internal class AppleDeviceCommands(
    private val runJson: suspend (List<String>, Long) -> CommandRunner.JsonResult = CommandRunner::runJson,
    private val nanoTime: () -> Long = System::nanoTime,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
    private val queueWaitMillis: Long = 5_000,
) {
    private data class Query(val deviceId: String?, val argv: List<String>)
    private data class Cached(val payload: String, val completedAt: Long)

    private class DeviceSlot {
        val permit = Mutex()
        val reads = mutableMapOf<Query, Flight>()
        var reservations = 0
    }

    private class Flight(val slot: DeviceSlot, val task: Deferred<String>) {
        var callers = 1
    }

    private val lock = Any()
    private val slots = mutableMapOf<String?, DeviceSlot>()
    private val cache = linkedMapOf<Query, Cached>()

    suspend fun read(
        deviceId: String?,
        argv: List<String>,
        timeoutSeconds: Long = 60,
        remember: Boolean = true,
    ): String {
        currentCoroutineContext().ensureActive()
        val query = Query(deviceId, argv)
        val flight = synchronized(lock) {
            if (remember) {
                val now = nanoTime()
                cache.values.removeAll { now - it.completedAt >= CacheNanos }
                cache[query]?.let { return it.payload }
            }
            val current = slots[deviceId]?.reads?.get(query)
            current?.also { it.callers++ } ?: startRead(reserve(deviceId), query, timeoutSeconds, remember)
        }
        try {
            return flight.task.await()
        } finally {
            val abandoned = synchronized(lock) {
                --flight.callers == 0 && flight.slot.reads.remove(query, flight)
            }
            if (abandoned) flight.task.cancel()
        }
    }

    suspend fun mutate(deviceId: String, block: suspend (suspend (List<String>, Long) -> String) -> Unit) {
        currentCoroutineContext().ensureActive()
        val slot = synchronized(lock) { reserve(deviceId) }
        try {
            inDeviceSlot(slot) {
                synchronized(lock) { cache.keys.removeAll { it.deviceId == deviceId } }
                block { argv, timeoutSeconds -> runJson(argv, timeoutSeconds).payload }
            }
        } finally {
            synchronized(lock) { release(deviceId, slot) }
        }
    }

    private fun startRead(slot: DeviceSlot, query: Query, timeoutSeconds: Long, remember: Boolean): Flight {
        lateinit var flight: Flight
        val task = scope.async(start = CoroutineStart.LAZY) {
            inDeviceSlot(slot) {
                try {
                    val result = runJson(query.argv, timeoutSeconds)
                    if (remember && result.succeeded && hasResult(result.payload)) {
                        synchronized(lock) {
                            if (slot.reads[query] === flight) {
                                cache[query] = Cached(result.payload, nanoTime())
                                if (cache.size > CacheEntries) cache.remove(cache.keys.first())
                            }
                        }
                    }
                    result.payload
                } finally {
                    synchronized(lock) { slot.reads.remove(query, flight) }
                }
            }
        }
        flight = Flight(slot, task)
        slot.reads[query] = flight
        task.invokeOnCompletion {
            synchronized(lock) {
                slot.reads.remove(query, flight)
                release(query.deviceId, slot)
            }
        }
        return flight
    }

    private fun reserve(deviceId: String?): DeviceSlot = slots.getOrPut(deviceId) { DeviceSlot() }.also {
        check(it.reservations < MaxReservations) { "The devicectl command queue is full. Retry shortly." }
        it.reservations++
    }

    private fun release(deviceId: String?, slot: DeviceSlot) {
        if (--slot.reservations == 0) slots.remove(deviceId, slot)
    }

    private suspend fun <T> inDeviceSlot(slot: DeviceSlot, block: suspend () -> T): T {
        var acquired = false
        try {
            val admitted = withTimeoutOrNull(queueWaitMillis) {
                slot.permit.lock()
                acquired = true
            }
            check(admitted != null) { "Waited $queueWaitMillis ms for another devicectl command to finish. Retry shortly." }
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            if (acquired) slot.permit.unlock()
        }
    }

    private fun hasResult(payload: String): Boolean = runCatching {
        (Json.parseToJsonElement(payload) as? JsonObject)?.get("result") is JsonObject
    }.getOrDefault(false)

    companion object {
        val Shared = AppleDeviceCommands()
        private val CacheNanos = TimeUnit.SECONDS.toNanos(3)
        private const val CacheEntries = 128
        private const val MaxReservations = 9
    }
}
