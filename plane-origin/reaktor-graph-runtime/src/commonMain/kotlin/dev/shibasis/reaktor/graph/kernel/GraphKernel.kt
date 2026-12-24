package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.DualStack
import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeLibrary
import dev.shibasis.reaktor.portgraph.graph.Topology

/**
 * The dependency topology and offer resolution of reaktor-graph-runtime, with a pure Kotlin core and a
 * C++23 core in `libreaktor_graph` that answer bit for bit alike. `spec/graph.spec.json` and
 * `parity/vectors.txt` pin both. Every function throws [IllegalArgumentException] on input that breaks
 * an admission rule of the spec.
 */
interface GraphKernel {
    val backend: KernelBackend

    /** Every member once, consumers before the providers they consume from, as [Topology.teardown] defines. */
    fun teardown(topology: Topology): IntArray

    /** For each member, true when it lies on a dependency cycle. */
    fun cycles(topology: Topology): BooleanArray

    /** For each member, true when another [active] member consumes from it, so it may not drain yet. */
    fun relied(topology: Topology, active: BooleanArray): BooleanArray

    /** What the consumer of [query] takes from its candidates in one wiring pass. */
    fun resolve(query: OfferQuery): Resolution

    companion object {
        val Library: NativeLibrary =
            NativeLibrary("graph", abiVersion = 1, specFingerprint = 0xe0c3ef468f42566bUL.toLong())

        private val stack = DualStack(Library, PureGraphKernel, ::nativeGraphKernel)

        fun select(backend: KernelBackend = KernelBackend.Auto): GraphKernel = stack.select(backend)
    }
}

internal expect fun nativeGraphKernel(): GraphKernel?
