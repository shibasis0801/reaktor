package dev.shibasis.reaktor.surface

import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Explicit control phase for [TooltipKernel] (replacing implicit `(shown, pending)` flag inference). */
enum class TooltipPhase {
    Hidden,
    Opening,
    Shown,
    Closing,
}

/**
 * Compiled [StateMachine] governing [TooltipKernel] visibility transitions.
 *
 * [TooltipPhase.Opening] and [TooltipPhase.Closing] are `inFlight` states with timed exits matching
 * [TooltipKernel.delay] and [TooltipKernel.linger].
 */
object TooltipMachine : StateMachine<TooltipPhase>(
    states = TooltipPhase.entries,
    entry = setOf(TooltipPhase.Hidden),
    inFlight = setOf(TooltipPhase.Opening, TooltipPhase.Closing),
) {
    val scheduleOpen by move(
        setOf(TooltipPhase.Hidden, TooltipPhase.Opening, TooltipPhase.Shown, TooltipPhase.Closing),
        into = TooltipPhase.Opening,
    )
    val openNow by move(setOf(TooltipPhase.Hidden, TooltipPhase.Opening, TooltipPhase.Closing), into = TooltipPhase.Shown)
    val openElapsed by move(TooltipPhase.Opening, into = setOf(TooltipPhase.Shown, TooltipPhase.Hidden), after = 350.milliseconds)
    val scheduleClose by move(setOf(TooltipPhase.Shown, TooltipPhase.Closing), into = TooltipPhase.Closing)
    val closeNow by move(setOf(TooltipPhase.Opening, TooltipPhase.Shown, TooltipPhase.Closing), into = TooltipPhase.Hidden)
    val closeElapsed by move(TooltipPhase.Closing, into = setOf(TooltipPhase.Hidden, TooltipPhase.Shown), after = 120.milliseconds)
    val cancel by move(TooltipPhase.Opening to TooltipPhase.Hidden, TooltipPhase.Closing to TooltipPhase.Shown)
}

data class TooltipProperties(val enabled: Boolean = true)

data class TooltipState(
    val shown: Boolean = false,
    val anchorHovered: Boolean = false,
    val tipHovered: Boolean = false,
    val focusVisible: Boolean = false,
    val suppressed: Boolean = false,
    val pressed: Boolean = false,
    val pending: Ticket? = null,
    val nextTicket: Long = 1,
) {
    val phase: TooltipPhase
        get() = when {
            !shown && pending == null -> TooltipPhase.Hidden
            !shown -> TooltipPhase.Opening
            pending == null -> TooltipPhase.Shown
            else -> TooltipPhase.Closing
        }
}

sealed interface TooltipInput {
    data class AnchorHover(val inside: Boolean, val warm: Boolean) : TooltipInput
    data class TipHover(val inside: Boolean) : TooltipInput
    data class Focus(val focused: Boolean, val visible: Boolean) : TooltipInput
    data object Press : TooltipInput
    data object Release : TooltipInput
    data object Escape : TooltipInput
    data object Scroll : TooltipInput
    data class Elapsed(val ticket: Ticket) : TooltipInput
}

sealed interface TooltipEvent {
    data object Shown : TooltipEvent
    data object Hidden : TooltipEvent
}

data class TooltipKernel(
    val delay: Duration = 350.milliseconds,
    val linger: Duration = 120.milliseconds,
) : BehaviorKernel<TooltipProperties, TooltipState, TooltipInput, TooltipEvent> {
    override fun initial(properties: TooltipProperties) = TooltipState()

    override fun reduce(properties: TooltipProperties, state: TooltipState, input: TooltipInput): Reduction<TooltipState, TooltipEvent> {
        val reduced = when (input) {
            is TooltipInput.AnchorHover ->
                if (input.inside) settle(properties, state.copy(anchorHovered = true), at = if (input.warm) Duration.ZERO else delay)
                else settle(properties, state.copy(anchorHovered = false, suppressed = false), at = linger)
            is TooltipInput.TipHover -> settle(properties, state.copy(tipHovered = input.inside), at = linger)
            is TooltipInput.Focus -> {
                val visible = input.focused && input.visible
                if (visible == state.focusVisible) Reduction(state)
                else settle(properties, state.copy(focusVisible = visible, suppressed = false), at = Duration.ZERO)
            }
            TooltipInput.Press -> hold(settle(properties, state.copy(suppressed = true, pressed = true), at = Duration.ZERO))
            TooltipInput.Release -> Reduction(state.copy(pressed = false))
            TooltipInput.Escape, TooltipInput.Scroll -> settle(properties, state.copy(suppressed = true, tipHovered = false), at = Duration.ZERO)
            is TooltipInput.Elapsed ->
                if (input.ticket != state.pending) Reduction(state)
                else {
                    val held = if (state.pressed) state.copy(suppressed = false, anchorHovered = true) else state
                    turn(held.copy(pending = null), properties.enabled && held.wanted)
                }
        }
        val before = state.phase
        val after = reduced.state.phase
        check(before == after || TooltipMachine.allows(before, after)) {
            "TooltipMachine forbids transition $before -> $after on $input"
        }
        return reduced
    }

    override fun reconcile(properties: TooltipProperties, state: TooltipState): Reduction<TooltipState, TooltipEvent> =
        if (!properties.enabled && state.shown) turn(state.copy(pending = null), false, cancel(state.pending)) else Reduction(state)

    private fun settle(properties: TooltipProperties, state: TooltipState, at: Duration): Reduction<TooltipState, TooltipEvent> {
        val wanted = properties.enabled && state.wanted
        val cancel = cancel(state.pending)
        val idle = state.copy(pending = null)
        return when {
            wanted == state.shown -> Reduction(idle, commands = cancel)
            at == Duration.ZERO -> turn(idle, wanted, cancel)
            else -> {
                val ticket = Ticket(state.nextTicket)
                Reduction(
                    state.copy(pending = ticket, nextTicket = state.nextTicket + 1),
                    commands = cancel + LocalCommand.Schedule(ticket, at, TooltipInput.Elapsed(ticket)),
                )
            }
        }
    }

    private fun hold(pressed: Reduction<TooltipState, TooltipEvent>): Reduction<TooltipState, TooltipEvent> {
        val ticket = Ticket(pressed.state.nextTicket)
        return Reduction(
            pressed.state.copy(pending = ticket, nextTicket = ticket.value + 1),
            pressed.events,
            commands = pressed.commands + LocalCommand.Schedule(ticket, delay, TooltipInput.Elapsed(ticket)),
        )
    }

    private fun turn(state: TooltipState, shown: Boolean, commands: List<LocalCommand> = emptyList()): Reduction<TooltipState, TooltipEvent> =
        if (state.shown == shown) Reduction(state, commands = commands)
        else Reduction(state.copy(shown = shown), listOf(if (shown) TooltipEvent.Shown else TooltipEvent.Hidden), commands = commands)

    private fun cancel(ticket: Ticket?): List<LocalCommand> = listOfNotNull(ticket?.let(LocalCommand::Cancel))
}

private val TooltipState.wanted: Boolean get() = !suppressed && (anchorHovered || tipHovered || focusVisible)
