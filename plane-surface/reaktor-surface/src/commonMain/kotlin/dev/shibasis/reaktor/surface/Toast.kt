package dev.shibasis.reaktor.surface

import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Explicit control phase for [ToastKernel]. */
enum class ToastPhase {
    Idle,
    Showing,
    Held,
}

/**
 * Compiled [StateMachine] governing [ToastKernel] presentation, timer hold, and dismissal.
 */
object ToastMachine : StateMachine<ToastPhase>(
    states = ToastPhase.entries,
    entry = setOf(ToastPhase.Idle),
    inFlight = setOf(ToastPhase.Showing),
) {
    val show by move(
        ToastPhase.Idle to ToastPhase.Showing,
        ToastPhase.Showing to ToastPhase.Showing,
        ToastPhase.Held to ToastPhase.Held,
    )
    val hold by move(ToastPhase.Showing, into = ToastPhase.Held)
    val release by move(ToastPhase.Held, into = ToastPhase.Showing)
    val expire by move(ToastPhase.Showing, into = setOf(ToastPhase.Idle, ToastPhase.Showing), after = 4.seconds)
    val dismiss by choice(
        ToastPhase.Showing to setOf(ToastPhase.Idle, ToastPhase.Showing),
        ToastPhase.Held to setOf(ToastPhase.Idle, ToastPhase.Held),
    )
}

data class ToastEntry(val id: Long, val message: String, val duration: Duration)

data class ToastState(
    val shown: ToastEntry? = null,
    val waiting: List<ToastEntry> = emptyList(),
    val ticket: Ticket? = null,
    val nextTicket: Long = 1,
) {
    val phase: ToastPhase
        get() = when {
            shown == null -> ToastPhase.Idle
            ticket == null -> ToastPhase.Held
            else -> ToastPhase.Showing
        }
}

sealed interface ToastInput {
    data class Show(val entry: ToastEntry, val replace: Boolean = false) : ToastInput
    data class Elapsed(val ticket: Ticket) : ToastInput
    data class Dismiss(val id: Long) : ToastInput
    data class Hold(val holding: Boolean) : ToastInput
}

sealed interface ToastEvent {
    data class Shown(val entry: ToastEntry) : ToastEvent
    data class Hidden(val entry: ToastEntry) : ToastEvent
}

object ToastKernel : BehaviorKernel<Unit, ToastState, ToastInput, ToastEvent> {
    override fun initial(properties: Unit) = ToastState()

    override fun reduce(properties: Unit, state: ToastState, input: ToastInput): Reduction<ToastState, ToastEvent> {
        val reduced = when (input) {
            is ToastInput.Show -> {
                val shown = state.shown
                when {
                    shown == null -> present(state, input.entry, emptyList(), emptyList())
                    input.replace -> present(state.copy(waiting = emptyList()), input.entry, listOf(ToastEvent.Hidden(shown)), listOfNotNull(state.ticket?.let { LocalCommand.Cancel(it) }))
                    else -> Reduction(state.copy(waiting = state.waiting + input.entry))
                }
            }
            is ToastInput.Elapsed ->
                if (input.ticket != state.ticket) Reduction(state)
                else next(state, emptyList())
            is ToastInput.Dismiss ->
                if (state.shown?.id != input.id) Reduction(state)
                else next(state, listOfNotNull(state.ticket?.let { LocalCommand.Cancel(it) }))
            is ToastInput.Hold -> {
                val shown = state.shown
                when {
                    shown == null || input.holding == state.held -> Reduction(state)
                    input.holding -> Reduction(state.copy(ticket = null), commands = listOfNotNull(state.ticket?.let { LocalCommand.Cancel(it) }))
                    else -> timed(state, shown, emptyList(), emptyList())
                }
            }
        }
        val before = state.phase
        val after = reduced.state.phase
        check(before == after || ToastMachine.allows(before, after)) {
            "ToastMachine forbids transition $before -> $after on $input"
        }
        return reduced
    }

    private fun next(state: ToastState, commands: List<LocalCommand>): Reduction<ToastState, ToastEvent> {
        val hidden = listOfNotNull(state.shown?.let { ToastEvent.Hidden(it) })
        val following = state.waiting.firstOrNull()
            ?: return Reduction(state.copy(shown = null, ticket = null), hidden, commands = commands)
        return present(state.copy(waiting = state.waiting.drop(1)), following, hidden, commands)
    }

    private fun present(
        state: ToastState,
        entry: ToastEntry,
        before: List<ToastEvent>,
        commands: List<LocalCommand>,
    ): Reduction<ToastState, ToastEvent> =
        if (state.held) Reduction(state.copy(shown = entry), before + ToastEvent.Shown(entry), commands = commands)
        else timed(state, entry, before + ToastEvent.Shown(entry), commands)

    private fun timed(
        state: ToastState,
        entry: ToastEntry,
        events: List<ToastEvent>,
        commands: List<LocalCommand>,
    ): Reduction<ToastState, ToastEvent> {
        val ticket = Ticket(state.nextTicket)
        return Reduction(
            state.copy(shown = entry, ticket = ticket, nextTicket = state.nextTicket + 1),
            events,
            commands = commands + LocalCommand.Schedule(ticket, entry.duration, ToastInput.Elapsed(ticket)),
        )
    }
}

private val ToastState.held: Boolean get() = shown != null && ticket == null
