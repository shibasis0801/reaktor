package dev.shibasis.reaktor.surface.prototype

import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration.Companion.seconds

enum class PrototypePhase {
    Idle,
    Active,
    Updating,
    Faulted,
    Disposed,
}

/** Explicit lifecycle state machine for a live rapid-prototyping UI session. */
object PrototypeLifecycle : StateMachine<PrototypePhase>(
    states = PrototypePhase.entries,
    entry = setOf(PrototypePhase.Idle),
    finals = setOf(PrototypePhase.Disposed),
    inFlight = setOf(PrototypePhase.Updating),
    name = "PrototypeLifecycle",
) {
    val mount by move(setOf(PrototypePhase.Idle, PrototypePhase.Faulted), into = PrototypePhase.Active)
    val beginUpdate by move(PrototypePhase.Active, into = PrototypePhase.Updating)
    val commitUpdate by move(PrototypePhase.Updating, into = PrototypePhase.Active)
    val failUpdate by move(PrototypePhase.Updating, into = PrototypePhase.Faulted)
    val updateTimedOut by move(PrototypePhase.Updating, into = PrototypePhase.Faulted, after = 5.seconds)
    val unmount by move(setOf(PrototypePhase.Active, PrototypePhase.Faulted), into = PrototypePhase.Idle)
    val dispose by move(
        setOf(PrototypePhase.Idle, PrototypePhase.Active, PrototypePhase.Faulted),
        into = PrototypePhase.Disposed,
    )
}

/**
 * Binary logic channel backing an updatable prototype flow.
 * Connects directly to `HotSwapFlowRuntime.invokeStruct` (Hermes + `reaktor-ffi`) on mobile,
 * or pure Kotlin reducers on Desktop/tests.
 */
fun interface PrototypeLogicChannel {
    fun dispatch(eventBytes: ByteArray): ByteArray
}

sealed interface PrototypeState {
    data object Idle : PrototypeState
    data class Active(val document: BlueprintDocument, val eventCount: Long = 0L) : PrototypeState
    data class Faulted(val message: String, val lastGood: BlueprintDocument?) : PrototypeState
    data object Disposed : PrototypeState
}

class PrototypeSession(private var logic: PrototypeLogicChannel? = null) {
    private val lifecycle = MachineInstance(PrototypeLifecycle)
    private val mutableState = MutableStateFlow<PrototypeState>(PrototypeState.Idle)
    val state: StateFlow<PrototypeState> = mutableState.asStateFlow()

    val phase: PrototypePhase get() = lifecycle.state

    fun bindLogic(channel: PrototypeLogicChannel?) {
        logic = channel
    }

    fun mount(document: BlueprintDocument) {
        if (lifecycle.state == PrototypePhase.Active) {
            lifecycle.fire(PrototypeLifecycle.beginUpdate)
            mutableState.value = PrototypeState.Active(document, currentEventCount())
            lifecycle.fire(PrototypeLifecycle.commitUpdate)
            return
        }
        lifecycle.fire(PrototypeLifecycle.mount)
        mutableState.value = PrototypeState.Active(document)
    }

    fun mountBinary(blueprintBytes: ByteArray): BlueprintDocument {
        val document = PrototypeWireCodec.decodeBlueprint(blueprintBytes)
        mount(document)
        return document
    }

    fun dispatch(event: BlueprintEvent): BlueprintDocument? {
        val channel = logic ?: return null
        if (lifecycle.state != PrototypePhase.Active) return null
        val previous = (mutableState.value as? PrototypeState.Active)?.document
        lifecycle.fire(PrototypeLifecycle.beginUpdate)
        return try {
            val request = PrototypeWireCodec.encodeEvent(event)
            val response = channel.dispatch(request)
            val next = if (response.isEmpty()) previous else PrototypeWireCodec.decodeBlueprint(response)
            if (next != null) {
                mutableState.value = PrototypeState.Active(next, currentEventCount() + 1L)
            }
            lifecycle.fire(PrototypeLifecycle.commitUpdate)
            next
        } catch (failure: Throwable) {
            mutableState.value = PrototypeState.Faulted(
                message = failure.message ?: failure::class.simpleName ?: "Prototype dispatch failed",
                lastGood = previous,
            )
            lifecycle.fire(PrototypeLifecycle.failUpdate)
            null
        }
    }

    fun unmount() {
        if (lifecycle.tryFire(PrototypeLifecycle.unmount) != null) {
            mutableState.value = PrototypeState.Idle
        }
    }

    fun dispose() {
        if (lifecycle.tryFire(PrototypeLifecycle.dispose) != null) {
            mutableState.value = PrototypeState.Disposed
        }
    }

    private fun currentEventCount(): Long =
        (mutableState.value as? PrototypeState.Active)?.eventCount ?: 0L
}
