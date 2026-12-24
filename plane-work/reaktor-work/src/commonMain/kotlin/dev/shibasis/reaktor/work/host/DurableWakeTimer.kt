package dev.shibasis.reaktor.work.host

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.ObjectDatabase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.Serializable
import kotlin.time.Clock

class DurableWakeTimer(
    private val database: ObjectDatabase,
    private val key: String,
    private val clock: Clock,
    private val onFailure: (Exception) -> Unit,
) {
    constructor(database: ObjectDatabase, key: String, clock: Clock = Clock.System) :
        this(database, key, clock, { throw it })

    private val changes = Channel<Unit>(Channel.CONFLATED)

    fun changed() {
        changes.trySend(Unit)
    }

    suspend fun run(nextDue: (Long) -> Long?, tick: suspend (Long) -> Boolean, flush: suspend () -> Unit = {}) {
        val state = WakeLoopState()
        while (true) {
            currentCoroutineContext().ensureActive()
            val error = runCatchingCancellable {
                step(state, nextDue, tick, flush)
                state.reportedFailure = false
            }.exceptionOrNull()
            if (error != null) {
                if (error !is Exception) throw error
                currentCoroutineContext().ensureActive()
                if (!state.reportedFailure) {
                    onFailure(error)
                    state.reportedFailure = true
                }
                if (awaitWake(state.retryAt)) state.retryAt = null
            }
        }
    }

    private suspend fun step(
        state: WakeLoopState,
        nextDue: (Long) -> Long?,
        tick: suspend (Long) -> Boolean,
        flush: suspend () -> Unit,
    ) {
        if (!state.loaded) {
            state.armed = database.get(STORE, key, Wake::class, Wake.serializer())?.value
            state.retryAt = state.armed?.at
            state.loaded = true
        }
        state.armed = syncWake(state.armed, nextDue, flush)
        state.retryAt = state.armed?.at
        if (!awaitWake(state.retryAt)) return
        state.retryAt = null
        val at = now()
        val due = nextDue(at)
        if (due != null && due <= at && !tick(at)) changes.receive()
    }

    private suspend fun syncWake(
        armed: Wake?,
        nextDue: (Long) -> Long?,
        flush: suspend () -> Unit,
    ): Wake? {
        val at = now()
        val requested = nextDue(at)?.let(::Wake)
        flush()
        val alreadyDue = armed != null && requested != null && armed.at <= at && requested.at <= at
        if (requested == armed || alreadyDue) return armed
        if (requested == null) {
            database.delete(STORE, key)
        } else {
            database.put(STORE, key, requested, Wake.serializer())
        }
        return requested
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitWake(deadline: Long?): Boolean {
        if (deadline == null) {
            changes.receive()
            return false
        }
        return select {
            changes.onReceive { false }
            onTimeout((deadline - now()).coerceAtLeast(0L)) { true }
        }
    }

    private fun now() = clock.now().toEpochMilliseconds()

    private class WakeLoopState(
        var loaded: Boolean = false,
        var armed: Wake? = null,
        var retryAt: Long? = null,
        var reportedFailure: Boolean = false,
    )

    @Serializable
    private data class Wake(val at: Long)

    private companion object {
        const val STORE = "__reaktor_work_wakes"
    }
}
