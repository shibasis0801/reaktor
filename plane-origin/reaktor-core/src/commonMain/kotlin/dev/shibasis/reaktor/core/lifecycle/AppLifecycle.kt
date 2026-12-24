package dev.shibasis.reaktor.core.lifecycle

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Coarse application visibility and interactivity phase across all targets. */
enum class AppPhase {
    Foreground,
    Inactive,
    Background,
}

/**
 * Process-level application lifecycle contract across mobile, desktop, browser, and worker targets.
 *
 * Implementations must be event-driven with zero idle polling or background coroutines at rest.
 */
interface AppLifecycle : AutoCloseable {
    /** Current deduplicated application phase. */
    val state: StateFlow<AppPhase>

    /** Hot event stream emitted strictly when transitioning into [AppPhase.Foreground]. */
    val foregroundEvents: Flow<Unit>

    override fun close()
}

val AppLifecycle.isForeground: Boolean
    get() = state.value == AppPhase.Foreground

/** Host-registered process lifecycle slot mirroring [dev.shibasis.reaktor.core.memory.MemoryPressure]. */
@Suppress("PropertyName")
var Feature.AppLifecycle by CreateSlot<AppLifecycle>()

internal class AppLifecycleState(initial: AppPhase) {
    private val lock = SynchronizedObject()
    private var closed = false
    private val mutableState = MutableStateFlow(initial)
    private val mutableForegroundEvents = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = FOREGROUND_EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val state: StateFlow<AppPhase> = mutableState.asStateFlow()
    val foregroundEvents: Flow<Unit> = mutableForegroundEvents.asSharedFlow()

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun transition(next: AppPhase): Boolean {
        val enteredForeground = synchronized(lock) {
            if (closed || mutableState.value == next) return false
            mutableState.value = next
            next == AppPhase.Foreground
        }
        if (enteredForeground) {
            mutableForegroundEvents.tryEmit(Unit)
        }
        return true
    }

    fun markClosed(): Boolean = synchronized(lock) {
        if (closed) return false
        closed = true
        true
    }

    private companion object {
        const val FOREGROUND_EVENT_BUFFER = 16
    }
}

/** Deterministic in-memory [AppLifecycle] test double for common and platform unit tests. */
class FakeAppLifecycle(
    initialPhase: AppPhase = AppPhase.Foreground,
) : AppLifecycle {
    private val lifecycleState = AppLifecycleState(initialPhase)

    override val state: StateFlow<AppPhase> = lifecycleState.state
    override val foregroundEvents: Flow<Unit> = lifecycleState.foregroundEvents

    val closed: Boolean
        get() = lifecycleState.isClosed

    fun transition(phase: AppPhase): Boolean = lifecycleState.transition(phase)

    fun enterForeground(): Boolean = transition(AppPhase.Foreground)

    fun enterInactive(): Boolean = transition(AppPhase.Inactive)

    fun enterBackground(): Boolean = transition(AppPhase.Background)

    override fun close() {
        lifecycleState.markClosed()
    }
}
