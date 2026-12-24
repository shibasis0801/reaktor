package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.DualStack
import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeLibrary
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.lifecycle.InertialPhase
import dev.shibasis.reaktor.state.lifecycle.InertialSignal

/**
 * Table execution for reaktor-state: admitting compiled [Table]s, answering their moves and stepping the
 * inertial lifecycle, with a pure Kotlin core and a C++23 core in `libreaktor_state` that answer alike.
 * `spec/state.spec.json` and `parity/vectors.txt` pin both.
 */
interface StateKernel {
    val backend: KernelBackend

    /** Binds [table] to this core, or throws [IllegalArgumentException] when it breaks an admission rule. */
    fun load(table: Table): Transitions

    /** The phase [signal] moves [phase] into, or null when [phase] does not hear [signal]. */
    fun inertialStep(phase: InertialPhase, signal: InertialSignal): InertialPhase?

    companion object {
        val Library: NativeLibrary =
            NativeLibrary("state", abiVersion = 1, specFingerprint = 0xf5192a4bbdc0c76eUL.toLong())

        private val stack = DualStack(Library, PureStateKernel, ::nativeStateKernel)

        fun select(backend: KernelBackend = KernelBackend.Auto): StateKernel = stack.select(backend)
    }
}

internal expect fun nativeStateKernel(): StateKernel?
