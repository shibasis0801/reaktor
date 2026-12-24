package dev.shibasis.reaktor.remote.protocol

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** By default each authenticated connection advances a peer's epoch. A generation admits concurrent peers. */
@OptIn(ExperimentalAtomicApi::class)
class SessionEpochFence private constructor(initialEpoch: Long?, private val shared: Boolean) {
    constructor(initialEpoch: Long? = null) : this(initialEpoch, false)

    private val accepted = AtomicReference(initialEpoch)

    internal fun isCurrent(epoch: Long): Boolean = accepted.load() == epoch

    /** Invalidate every connection in this generation, including connections still authenticating. */
    fun retire() {
        check(shared) { "Only a shared generation can be retired" }
        accepted.store(null)
    }

    internal fun advance(epoch: Long): Boolean {
        if (shared) return isCurrent(epoch)
        while (true) {
            val previous = accepted.load()
            if (previous != null && epoch.toULong() <= previous.toULong()) return false
            if (accepted.compareAndSet(previous, epoch)) return true
        }
    }

    companion object {
        fun generation(epoch: Long): SessionEpochFence {
            require(epoch != 0L) { "A generation needs a nonzero epoch" }
            return SessionEpochFence(epoch, true)
        }
    }
}
