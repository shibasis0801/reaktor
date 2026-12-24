package dev.shibasis.reaktor.actor

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.Channel

/** Each lifecycle request has a reserved slot, even when the death-watch queue is saturated. */
internal class SignalInbox {
    private val lock = SynchronizedObject()
    private val notifications = ArrayDeque<ActorSignal.Terminated>()
    private var stop: ActorSignal.Stop? = null
    private var pause: ActorSignal.Pause? = null
    private var restart: ActorSignal.Restart? = null
    private val dropped = atomic(0L)
    private val ready = Channel<Unit>(Channel.CONFLATED)

    val signalsDropped: Long get() = dropped.value
    val wake get() = ready.onReceive

    fun offer(signal: ActorSignal) {
        synchronized(lock) {
            if (stop != null) {
                dropped.incrementAndGet()
                return
            }
            when (signal) {
                is ActorSignal.Stop -> retire(signal)
                is ActorSignal.Pause -> {
                    if (pause != null) dropped.incrementAndGet()
                    if (signal.targetGeneration > (pause?.targetGeneration ?: -1)) pause = signal
                }
                is ActorSignal.Restart -> {
                    if (restart == null) restart = signal else dropped.incrementAndGet()
                }
                is ActorSignal.Terminated -> {
                    if (notifications.size == CAPACITY) dropped.incrementAndGet() else notifications.addLast(signal)
                }
            }
        }
        ready.trySend(Unit)
    }

    private fun retire(signal: ActorSignal.Stop) {
        stop = signal
        if (pause != null) dropped.incrementAndGet()
        if (restart != null) dropped.incrementAndGet()
        dropped.addAndGet(notifications.size.toLong())
        notifications.clear()
        pause = null
        restart = null
    }

    fun poll(): ActorSignal? = if (ready.tryReceive().isSuccess) take() else null

    fun take(): ActorSignal? = synchronized(lock) {
        val signal = stop ?: pause?.also { pause = null } ?: restart?.also { restart = null }
            ?: notifications.removeFirstOrNull()
        if (restart != null || notifications.isNotEmpty()) ready.trySend(Unit)
        signal
    }

    internal companion object {
        const val CAPACITY = 64
    }
}
