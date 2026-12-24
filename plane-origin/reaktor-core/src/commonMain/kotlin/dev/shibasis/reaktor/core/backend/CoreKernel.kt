package dev.shibasis.reaktor.core.backend

import dev.shibasis.reaktor.core.time.ClockReading
import dev.shibasis.reaktor.core.truth.TruthClass
import kotlin.uuid.Uuid

/**
 * The sans-I/O arithmetic of reaktor-core — the truth lattice, stable identities and hybrid logical clock
 * readings — with a pure Kotlin core and a C++23 core in `libreaktor_core`. Both answer every query alike;
 * `spec/core.spec.json` and `parity/vectors.txt` pin the shared answers.
 *
 * [TruthClass], `stableUuid`, `stableNodeId` and [ClockReading] answer through [select], so the C++23 core serves
 * them wherever it binds and the Kotlin core everywhere else. A `Clock` only supplies the time these readings take.
 *
 * Queries outside a kernel's domain throw [IllegalArgumentException] on either core.
 */
interface CoreKernel {
    val backend: KernelBackend

    /** [TruthClass.weaknessRank], the position [join] orders classes by. */
    fun truthRank(truth: TruthClass): Int

    fun join(first: TruthClass, second: TruthClass): TruthClass

    fun weakest(truths: List<TruthClass>): TruthClass

    /** The id of [name] in [namespace], which ends in ':'. */
    fun uuid(namespace: String, name: String): Uuid

    /** The id of the node declared as [name] under the dotted property path [parent]. */
    fun nodeId(parent: String, name: String): Uuid

    /** The id of the node declared as [name] under the node that carries [parent]. */
    fun nodeId(parent: Uuid, name: String): Uuid

    fun next(last: ClockReading, nowMillis: Long): ClockReading

    fun observe(local: ClockReading, remote: ClockReading, nowMillis: Long, maxDriftMillis: Long): ClockReading?

    fun compare(first: ClockReading, second: ClockReading): Int

    companion object {
        val Library: NativeLibrary = NativeLibrary("core", abiVersion = 1, specFingerprint = 0x7ad2d959696da2e2)

        private val stack = DualStack(Library, PureCoreKernel, ::nativeCoreKernel)

        fun select(backend: KernelBackend = KernelBackend.Auto): CoreKernel = stack.select(backend)
    }
}

internal expect fun nativeCoreKernel(): CoreKernel?
