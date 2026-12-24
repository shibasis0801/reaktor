package dev.shibasis.reaktor.ffi.graph

import dev.shibasis.reaktor.graph.ContractNode
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.remote
import dev.shibasis.reaktor.graph.serve
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.over

/**
 * Runtime language / VM descriptor for Tier-1 in-process bindings.
 */
enum class NativeRuntimeKind {
    Kotlin,
    Cpp23,
    StaticHermes,
    Wasm,
    Python,
    DotNet,
    Go,
}

/**
 * Physical locality descriptor for a [Service] node in a Reaktor Graph (V1 runtime, V3-aligned).
 *
 * Consumer nodes write `by consumes(MyService())` once and never change when the graph root
 * swaps a service from [InProcess] to [LocalProcess] (Tier-2 zero-copy SHM IPC, e.g., an external
 * Redis/SQLite daemon or local supervisor kernel) or [RemoteHost] (Tier-3 pipelined binary RPC).
 */
sealed interface RuntimePlace {
    data class InProcess(
        val runtime: NativeRuntimeKind = NativeRuntimeKind.Kotlin,
        val fastPath: Boolean = true,
    ) : RuntimePlace

    data class LocalProcess(
        val shmName: String,
        val controlSocket: String? = null,
    ) : RuntimePlace

    data class RemoteHost(
        val host: String,
        val port: Int,
        val tls: Boolean = false,
    ) : RuntimePlace
}

/**
 * Factory resolving a [RuntimePlace] into a concrete Tier-1/2/3 [Link].
 */
fun interface PlaceLinkFactory {
    fun linkFor(place: RuntimePlace, api: Service): Link
}

/**
 * Binds an in-process [Service] implementation onto the graph with fast-path execution enabled.
 */
fun <S : Service> Graph.serveFast(
    service: S,
    vararg interceptors: Interceptor,
): ContractNode<S> = remote(service over LocalLink(Served(service), fastPath = true), *interceptors)

/**
 * Binds a remote or cross-runtime [Service] contract onto the graph at the specified [RuntimePlace].
 *
 * Changing [place] between [RuntimePlace.InProcess], [RuntimePlace.LocalProcess], and
 * [RuntimePlace.RemoteHost] requires zero edits in any consumer node wired via `by consumes(...)`.
 */
fun <S : Service> Graph.remoteRuntime(
    place: RuntimePlace,
    api: S,
    factory: PlaceLinkFactory,
    vararg interceptors: Interceptor,
): ContractNode<S> = remote(api over factory.linkFor(place, api), *interceptors)
