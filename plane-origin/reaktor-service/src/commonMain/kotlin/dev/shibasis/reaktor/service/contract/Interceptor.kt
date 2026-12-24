package dev.shibasis.reaktor.service.contract

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

typealias Next<In, R> = suspend (Exchange<In, R>) -> R

interface Interceptor {
    val name: String get() = this::class.simpleName ?: "Interceptor"
    val position: Int get() = Position.Application
    val sides: Set<Side> get() = Side.Both
    val families: Set<Family> get() = AllFamilies

    suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R

    fun admits(exchange: Exchange<*, *>): Boolean = exchange.side in sides && exchange.family in families
}

object Position {
    const val Telemetry = 100
    const val Deadline = 200
    const val Retry = 300
    const val Security = 400
    const val Application = 500
}

private val AllFamilies: Set<Family> = Family.entries.toSet()

enum class InterceptorScope { Process, Graph, Node, Endpoint }

@Serializable
data class InterceptorShape(
    val name: String,
    val position: Int,
    val scope: String,
    val sides: List<String>,
    val families: List<String>,
)

class Installed(val interceptor: Interceptor, val scope: InterceptorScope, val depth: Int, val sequence: Int) {
    val shape: InterceptorShape
        get() = InterceptorShape(
            name = interceptor.name,
            position = interceptor.position,
            scope = scope.name,
            sides = interceptor.sides.map { it.name }.sorted(),
            families = interceptor.families.map { it.name }.sorted(),
        )
}

class Interceptors(val scope: InterceptorScope = InterceptorScope.Endpoint) {
    private val installed = atomic(emptyList<Interceptor>())
    private val mutationEpoch = atomic(0L)

    val all: List<Interceptor> get() = installed.value

    val version: Long get() = mutationEpoch.value

    fun add(vararg interceptor: Interceptor) {
        if (interceptor.isEmpty()) return
        installed.update { it + interceptor }
        mutationEpoch.incrementAndGet()
        if (scope == InterceptorScope.Process) globalVersionCounter.incrementAndGet()
    }

    fun remove(interceptor: Interceptor) {
        installed.update { current -> current.filterNot { it === interceptor } }
        mutationEpoch.incrementAndGet()
        if (scope == InterceptorScope.Process) globalVersionCounter.incrementAndGet()
    }

    fun at(depth: Int): List<Installed> = all.mapIndexed { index, it -> Installed(it, scope, depth, index) }

    companion object {
        private val globalVersionCounter = atomic(0L)
        val process = Interceptors(InterceptorScope.Process)

        val processVersion: Long get() = globalVersionCounter.value

        suspend fun <T> within(vararg interceptors: Interceptor, block: suspend () -> T): T {
            val inherited = currentCoroutineContext()[ScopedInterceptors]?.entries.orEmpty()
            val extra = interceptors.asList().installedAs(InterceptorScope.Endpoint, inherited.size + 1)
            return withContext(ScopedInterceptors(inherited + extra)) { block() }
        }

        fun install(interceptor: Interceptor): () -> Unit {
            process.add(interceptor)
            return { process.remove(interceptor) }
        }

        fun ordered(vararg layers: List<Installed>): List<Installed> =
            layers.flatMap { it }.sortedWith(
                compareBy<Installed>({ it.interceptor.position }, { it.scope.ordinal }, { it.depth }, { it.sequence }),
            )
    }
}

fun interface InterceptorSource {
    fun interceptors(): List<Installed>

    companion object {
        val None = object : VersionedInterceptorSource {
            override val version: Long get() = 0L
            override fun interceptors(): List<Installed> = emptyList()
        }
    }
}

/**
 * Optional epoch-versioned interceptor source enabling O(1) cache validation without
 * walking graph hierarchies or allocating wrapper lists on every call.
 */
interface VersionedInterceptorSource : InterceptorSource {
    val version: Long
}

/**
 * Epoch-cached compiled interceptor chain eliminating per-call list allocation and sorting.
 */
internal class CompiledChain(
    val processVer: Long,
    val scopeVer: Long,
    val localVer: Long,
    val installed: List<Installed>,
) {
    val isEmpty: Boolean get() = installed.isEmpty()

    fun matches(processVer: Long, scopeVer: Long, localVer: Long): Boolean =
        this.processVer == processVer && this.scopeVer == scopeVer && this.localVer == localVer

    companion object {
        val Empty = CompiledChain(-1L, -1L, -1L, emptyList())
    }
}

fun Iterable<Interceptor>.installedAs(scope: InterceptorScope, depth: Int = 0): List<Installed> =
    mapIndexed { index, it -> Installed(it, scope, depth, index) }

internal class ScopedInterceptors(
    val entries: List<Installed>,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScopedInterceptors>
}

internal suspend fun <In, R> List<Installed>.proceed(exchange: Exchange<In, R>, terminal: Next<In, R>): R {
    val scoped = currentCoroutineContext()[ScopedInterceptors]
    val layers = if (scoped == null) this else Interceptors.ordered(this, scoped.entries)
    if (layers.isEmpty()) return terminal(exchange)
    val chain = layers.filter { it.interceptor.admits(exchange) }.map { it.interceptor }
    if (chain.isEmpty()) return terminal(exchange)
    suspend fun step(index: Int, current: Exchange<In, R>): R =
        if (index == chain.size) terminal(current) else chain[index].intercept(current) { step(index + 1, it) }
    return step(0, exchange)
}
