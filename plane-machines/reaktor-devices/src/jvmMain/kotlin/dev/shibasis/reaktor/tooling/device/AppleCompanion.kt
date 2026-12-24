package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.tooling.idb.IdbCompanion
import dev.shibasis.reaktor.tooling.idb.IdbCompanionClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

internal enum class CompanionPhase { Idle, Starting, Connected, Closed }

internal object CompanionLifecycle : StateMachine<CompanionPhase>(
    states = CompanionPhase.entries,
    entry = setOf(CompanionPhase.Idle),
    finals = setOf(CompanionPhase.Closed),
) {
    val start by move(CompanionPhase.Idle, into = CompanionPhase.Starting)
    val publish by move(CompanionPhase.Starting, into = CompanionPhase.Connected)
    val retry by move(setOf(CompanionPhase.Starting, CompanionPhase.Connected), into = CompanionPhase.Idle)
    val stop by move(CompanionPhase.entries.toSet() - CompanionPhase.Closed, into = CompanionPhase.Closed)
}

/** A device session publishes its process and channel together, including when close races startup. */
internal class AppleCompanion(private val start: suspend () -> IdbCompanion) : AutoCloseable {
    private val lock = Mutex()
    private val link = AtomicReference<Link>(Link.Idle)

    suspend fun client(): IdbCompanionClient = lock.withLock {
        val current = link.get()
        check(current != Link.Closed) { "Apple device session is closed" }
        if (current is Link.Connected) {
            if (current.process.alive) return@withLock current.client
            if (transfer(current, Link.Idle, CompanionLifecycle.retry)) {
                withContext(NonCancellable + Dispatchers.IO) { current.close() }
            }
        }
        connect()
    }

    private suspend fun connect(): IdbCompanionClient = coroutineScope {
        val starting = Link.Starting(coroutineContext.job)
        check(transfer(Link.Idle, starting, CompanionLifecycle.start)) { "Apple device session is closed" }
        try {
            open(starting)
        } finally {
            transfer(starting, Link.Idle, CompanionLifecycle.retry)
        }
    }

    private suspend fun open(starting: Link.Starting): IdbCompanionClient {
        val process = start()
        val client = runCatchingCancellable(process::client).onFailure { failure ->
            withContext(NonCancellable + Dispatchers.IO) {
                runCatchingCancellable(process::close).exceptionOrNull()?.let(failure::addSuppressed)
            }
        }.getOrThrow()
        val opened = Link.Connected(process, client)
        if (transfer(starting, opened, CompanionLifecycle.publish)) return client
        withContext(NonCancellable + Dispatchers.IO) { opened.close() }
        error("Apple device session closed while starting idb_companion")
    }

    private fun transfer(from: Link, to: Link, move: Move.To<CompanionPhase>): Boolean =
        link.compareAndSet(from, from.transition(to, move))

    override fun close() {
        val previous = link.getAndUpdate { current ->
            if (current == Link.Closed) current else current.transition(Link.Closed, CompanionLifecycle.stop)
        }
        when (previous) {
            is Link.Starting -> previous.job.cancel()
            is Link.Connected -> previous.close()
            Link.Idle, Link.Closed -> Unit
        }
    }

    private sealed class Link(private val phase: CompanionPhase) {
        fun transition(next: Link, move: Move.To<CompanionPhase>): Link {
            check(CompanionLifecycle.step(phase, move) == next.phase)
            return next
        }

        data object Idle : Link(CompanionPhase.Idle)
        data object Closed : Link(CompanionPhase.Closed)
        class Starting(val job: Job) : Link(CompanionPhase.Starting)

        class Connected(val process: IdbCompanion, val client: IdbCompanionClient) :
            Link(CompanionPhase.Connected), AutoCloseable {
            override fun close() {
                try {
                    client.close()
                } finally {
                    process.close()
                }
            }
        }
    }
}
