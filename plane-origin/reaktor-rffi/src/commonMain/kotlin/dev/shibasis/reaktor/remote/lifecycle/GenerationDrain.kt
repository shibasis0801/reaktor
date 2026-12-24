package dev.shibasis.reaktor.remote.lifecycle

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A generation can roll back a tentative cutoff. Retirement is irreversible, even with work outstanding. */
@OptIn(ExperimentalAtomicApi::class)
class GenerationDrain {
    private enum class Phase { Serving, Draining, Retired }
    private data class State(val phase: Phase, val active: Int)

    private val state = AtomicReference(State(Phase.Serving, 0))
    val accepting: Boolean get() = state.load().phase == Phase.Serving
    val active: Int get() = state.load().active

    fun enter(): Boolean {
        while (true) {
            val before = state.load()
            if (before.phase != Phase.Serving || before.active == Int.MAX_VALUE) return false
            if (state.compareAndSet(before, before.copy(active = before.active + 1))) return true
        }
    }

    fun leave() {
        while (true) {
            val before = state.load()
            check(before.active > 0) { "Unmatched terminal reply" }
            if (state.compareAndSet(before, before.copy(active = before.active - 1))) return
        }
    }

    fun cutoff() = move(Phase.Draining)
    fun resume() = move(Phase.Serving)
    fun retire() = move(Phase.Retired)

    private fun move(phase: Phase) {
        while (true) {
            val before = state.load()
            if (before.phase == Phase.Retired || before.phase == phase) return
            if (state.compareAndSet(before, before.copy(phase = phase))) return
        }
    }
}
