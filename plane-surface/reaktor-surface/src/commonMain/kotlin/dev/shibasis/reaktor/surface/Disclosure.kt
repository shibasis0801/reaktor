package dev.shibasis.reaktor.surface

import dev.shibasis.reaktor.state.StateMachine

enum class DisclosurePhase {
    Closed,
    Open,
}

object DisclosureMachine : StateMachine<DisclosurePhase>(
    states = DisclosurePhase.entries,
    entry = setOf(DisclosurePhase.Closed, DisclosurePhase.Open),
) {
    val open by move(DisclosurePhase.Closed, into = DisclosurePhase.Open)
    val close by move(DisclosurePhase.Open, into = DisclosurePhase.Closed)
}

data class DisclosureProperties(val expanded: Boolean, val enabled: Boolean = true) {
    val phase: DisclosurePhase get() = if (expanded) DisclosurePhase.Open else DisclosurePhase.Closed
}

data class DisclosureState(val mounted: Boolean = false, val lastSequence: Long = 0)

sealed interface DisclosureInput {
    data class Toggle(val sequence: Long) : DisclosureInput
    data class Choose(val key: String, val sequence: Long) : DisclosureInput
    data class Mounted(val first: PartKey?) : DisclosureInput
    data object Unmounted : DisclosureInput
    data object Dismiss : DisclosureInput
}

sealed interface DisclosureEvent {
    data class ExpandedChange(val expanded: Boolean) : DisclosureEvent
    data class Chosen(val key: String) : DisclosureEvent
}

object DisclosureKernel : BehaviorKernel<DisclosureProperties, DisclosureState, DisclosureInput, DisclosureEvent> {
    val Trigger = PartKey("trigger")

    override fun initial(properties: DisclosureProperties) = DisclosureState()

    override fun reduce(
        properties: DisclosureProperties,
        state: DisclosureState,
        input: DisclosureInput,
    ): Reduction<DisclosureState, DisclosureEvent> {
        val reduced = reduceInput(properties, state, input)
        verifyPhaseTransition(properties, reduced, input)
        return reduced
    }

    private fun reduceInput(
        properties: DisclosureProperties,
        state: DisclosureState,
        input: DisclosureInput,
    ): Reduction<DisclosureState, DisclosureEvent> = when (input) {
        is DisclosureInput.Toggle ->
            reduceToggle(properties, state, input)

        is DisclosureInput.Choose ->
            reduceChoose(properties, state, input)

        is DisclosureInput.Mounted ->
            Reduction(
                state.copy(mounted = true),
                commands = listOfNotNull(input.first?.let(LocalCommand::Focus)),
            )

        DisclosureInput.Unmounted ->
            Reduction(state.copy(mounted = false), commands = listOf(LocalCommand.Focus(Trigger)))

        DisclosureInput.Dismiss ->
            if (properties.expanded) {
                Reduction(state, listOf(DisclosureEvent.ExpandedChange(false)))
            } else {
                Reduction(state)
            }
    }

    private fun reduceToggle(
        properties: DisclosureProperties,
        state: DisclosureState,
        input: DisclosureInput.Toggle,
    ): Reduction<DisclosureState, DisclosureEvent> {
        if (!properties.enabled || input.sequence <= state.lastSequence) return Reduction(state)
        return Reduction(
            state.copy(lastSequence = input.sequence),
            listOf(DisclosureEvent.ExpandedChange(!properties.expanded)),
        )
    }

    private fun reduceChoose(
        properties: DisclosureProperties,
        state: DisclosureState,
        input: DisclosureInput.Choose,
    ): Reduction<DisclosureState, DisclosureEvent> {
        if (!properties.expanded || input.sequence <= state.lastSequence) return Reduction(state)
        return Reduction(
            state.copy(lastSequence = input.sequence),
            listOf(DisclosureEvent.Chosen(input.key), DisclosureEvent.ExpandedChange(false)),
            listOf(FeedbackCue.Impact),
        )
    }

    private fun verifyPhaseTransition(
        properties: DisclosureProperties,
        reduced: Reduction<DisclosureState, DisclosureEvent>,
        input: DisclosureInput,
    ) {
        val nextExpanded = reduced.events
            .filterIsInstance<DisclosureEvent.ExpandedChange>()
            .lastOrNull()
            ?.expanded
            ?: return
        val after = if (nextExpanded) DisclosurePhase.Open else DisclosurePhase.Closed
        check(properties.phase == after || DisclosureMachine.allows(properties.phase, after)) {
            "DisclosureMachine forbids ${properties.phase} -> $after on $input"
        }
    }
}
