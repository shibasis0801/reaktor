package dev.shibasis.reaktor.actor

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Registration and terminal publication share one linearization point. Deliver outside the registry lock. */
internal class TerminationWatch(private val address: ActorAddress) {
    private val terminal = atomic<ActorTerminationReason?>(null)
    private val lock = SynchronizedObject()
    private val observers = mutableMapOf<Any, (ActorSignal.Terminated) -> Unit>()
    val reason: ActorTerminationReason? get() = terminal.value

    fun register(owner: Any, deliver: (ActorSignal.Terminated) -> Unit) {
        val ended = synchronized(lock) {
            val current = terminal.value
            if (current == null) observers[owner] = deliver
            current
        }
        if (ended != null) deliver(ActorSignal.Terminated(address, ended))
    }

    fun remove(owner: Any) {
        synchronized(lock) { observers.remove(owner) }
    }

    fun terminate(reason: ActorTerminationReason) {
        val snapshot = synchronized(lock) {
            if (!terminal.compareAndSet(null, reason)) return
            observers.values.toList().also { observers.clear() }
        }
        val signal = ActorSignal.Terminated(address, reason)
        for (deliver in snapshot) deliver(signal)
    }
}
