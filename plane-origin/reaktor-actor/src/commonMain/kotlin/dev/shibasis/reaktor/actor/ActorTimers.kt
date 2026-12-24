package dev.shibasis.reaktor.actor

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.time.Duration

class ActorTimerHandle internal constructor(
    private val job: Job,
    private val onCancel: () -> Unit,
) {
    val isActive: Boolean get() = job.isActive

    fun cancel() {
        onCancel()
        job.cancel()
    }
}

/** Check ownership on dequeue, even when the scheduling coroutine has already completed. */
internal class TimerTick(
    val claim: () -> Boolean,
    val message: () -> Any,
)

internal class ActorTimerRegistry<M : Any>(
    private val scope: CoroutineScope,
    private val deliver: suspend (TimerTick) -> Unit,
) {
    private val lock = SynchronizedObject()
    private val timers = mutableMapOf<Any, Job>()

    val activeCount: Int get() = synchronized(lock) { timers.size }

    fun startTimer(timerKey: String, delay: Duration, message: M): ActorTimerHandle =
        schedule(timerKey, delay, null) { message }

    fun startPeriodicTimer(
        timerKey: String,
        interval: Duration,
        initialDelay: Duration,
        message: () -> M,
    ): ActorTimerHandle = schedule(timerKey, initialDelay, interval, message)

    fun scheduleUnkeyed(delay: Duration, message: M): ActorTimerHandle = schedule(Any(), delay, null) { message }

    fun everyUnkeyed(interval: Duration, message: () -> M): ActorTimerHandle =
        schedule(Any(), interval, interval, message)

    private fun schedule(
        key: Any,
        initialDelay: Duration,
        interval: Duration?,
        message: () -> M,
    ): ActorTimerHandle {
        require(interval == null || interval > Duration.ZERO) { "Periodic timer interval must be positive" }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            val tick = TimerTick({ claim(key, owner, interval == null) }, message)
            try {
                delay(initialDelay)
                while (isActive) {
                    deliver(tick)
                    delay(interval ?: return@launch)
                }
            } catch (_: ActorStoppedException) {
                claim(key, owner, remove = true)
            }
        }
        synchronized(lock) { timers.put(key, job) }?.cancel()
        job.invokeOnCompletion { cause ->
            if (cause != null) claim(key, job, remove = true)
        }
        job.start()
        return ActorTimerHandle(job) { claim(key, job, remove = true) }
    }

    private fun claim(key: Any, job: Job, remove: Boolean): Boolean = synchronized(lock) {
        if (timers[key] !== job) return@synchronized false
        if (remove) timers.remove(key)
        true
    }

    fun cancelTimer(timerKey: String): Boolean {
        val existing = synchronized(lock) { timers.remove(timerKey) } ?: return false
        existing.cancel()
        return true
    }

    fun cancelAll() {
        val jobs = synchronized(lock) { timers.values.toList().also { timers.clear() } }
        jobs.forEach { it.cancel() }
    }
}
