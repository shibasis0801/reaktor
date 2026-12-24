package dev.shibasis.reaktor.graph.core.node

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.GraphChange
import dev.shibasis.reaktor.graph.core.rewireTree
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** What a [GraphSlot] holds right now. */
sealed interface SlotContent<out K : Any> {
    /** No identity, so no graph. */
    data object Empty : SlotContent<Nothing>

    /** The graph built for [key], live and active. */
    data class Held<K : Any>(val key: K, val graph: Graph) : SlotContent<K>

    /** Building for [key] failed. The previous identity's graph is already gone. */
    data class Failed<K : Any>(val key: K, val error: Throwable) : SlotContent<K>

    /** The slot itself closed; it builds nothing more. */
    data object Closed : SlotContent<Nothing>
}

/**
 * A headless container holding at most one child graph, built for the current value of
 * [identity] and replaced whenever it changes: a signed-in session, a selected workspace, a
 * connected device, or a hot-swapped pack. Kernels and sidecars hold session-scoped graphs this
 * way without Compose.
 *
 * The next graph is built and wired before the previous one is retired, so pack replacement never
 * leaves an unconnected gap. A build that fails still retires the previous graph — it belongs to
 * an identity that is no longer current — and publishes [SlotContent.Failed]. A build overtaken by
 * a newer identity, or finished after the slot closed, is closed rather than shown.
 */
class GraphSlot<K : Any>(
    parent: Graph,
    private val identity: StateFlow<K?>,
    pattern: String = "",
    private val rewireOnChange: Boolean = true,
    private val build: (K) -> Graph,
) : ContainerNode(parent, pattern) {
    private val lock = SynchronizedObject()
    private val state = MutableStateFlow<SlotContent<K>>(SlotContent.Empty)
    private var collector: Job? = null

    val content: StateFlow<SlotContent<K>> = state.asStateFlow()

    /** The live child graph, or `null` when the slot is empty, failed or closed. */
    val child: Graph? get() = (state.value as? SlotContent.Held<K>)?.graph

    /** Starts following [identity]. Idempotent while it is already following. */
    fun start(): Unit = synchronized(lock) {
        if (state.value is SlotContent.Closed || collector?.isActive == true) return
        collector = coroutineScope.launch { identity.collectLatest(::settle) }
    }

    /** The identity [graph] was built for, while it is still the one held. */
    fun identityOf(graph: Graph): K? = (state.value as? SlotContent.Held<K>)?.takeIf { it.graph === graph }?.key

    private suspend fun settle(next: K?) {
        val current = state.value
        if (current is SlotContent.Held<K> && current.key == next) return
        if (next == null) {
            val retired = synchronized(lock) {
                if (state.value is SlotContent.Closed) false else swap(SlotContent.Empty) != null
            }
            if (retired && rewireOnChange) rootGraph().rewireTree(allowIncomplete = true)
            return
        }
        val built = runCatchingCancellable { build(next) }.getOrElse { failure ->
            val retired = synchronized(lock) {
                if (state.value is SlotContent.Closed) false else swap(SlotContent.Failed(next, failure)) != null
            }
            if (retired && rewireOnChange) rootGraph().rewireTree(allowIncomplete = true)
            return
        }
        try {
            currentCoroutineContext().ensureActive()
            val outcome = install(next, built)
            if (outcome.rejected != null) {
                outcome.rejected.close()
            } else if (outcome.installed != null) {
                graph.changed(GraphChange.Owned(outcome.installed))
            }
        } catch (overtaken: CancellationException) {
            built.close()
            throw overtaken
        }
    }

    private data class InstallOutcome(val installed: Graph? = null, val rejected: Graph? = null)

    /** Swaps [graph] in, or hands it back to be closed when the slot has closed. */
    private fun install(key: K, graph: Graph): InstallOutcome = synchronized(lock) {
        if (state.value is SlotContent.Closed) return InstallOutcome(rejected = graph)
        swap(SlotContent.Held(key, graph))
        InstallOutcome(installed = (state.value as? SlotContent.Held<K>)?.graph)
    }

    private fun swap(next: SlotContent<K>): Graph? {
        val previous = (state.value as? SlotContent.Held<K>)?.graph
        val held = next as? SlotContent.Held<K>
        if (held != null) {
            graphs.add(held.graph)
            activate(held.graph)
            if (rewireOnChange) {
                val wired = runCatching {
                    rootGraph().rewireTree(allowIncomplete = true, retiring = setOfNotNull(previous))
                }
                if (wired.isFailure) {
                    retire(held.graph)
                    state.value = SlotContent.Failed(held.key, wired.exceptionOrNull()!!)
                    previous?.let(::retire)
                    return previous
                }
            }
        }
        state.value = next
        previous?.let(::retire)
        return previous
    }

    private fun rootGraph(): Graph = generateSequence(graph) { it.parentGraph }.last()

    private fun retire(target: Graph) {
        graphs.remove(target)
        target.close()
    }

    override fun close() {
        synchronized(lock) {
            if (state.value is SlotContent.Closed) return
            collector?.cancel()
            (state.value as? SlotContent.Held<K>)?.graph?.let(::retire)
            state.value = SlotContent.Closed
        }
        super.close()
    }
}
