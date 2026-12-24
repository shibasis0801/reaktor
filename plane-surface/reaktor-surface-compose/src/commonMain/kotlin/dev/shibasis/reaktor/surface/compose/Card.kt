package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import dev.shibasis.reaktor.surface.Activated
import dev.shibasis.reaktor.surface.Held
import dev.shibasis.reaktor.surface.PressInput
import dev.shibasis.reaktor.surface.PressKernel
import dev.shibasis.reaktor.surface.PressProperties
import dev.shibasis.reaktor.surface.PressState
import dev.shibasis.reaktor.surface.ThemeSnapshot

data class CardProperties(
    val interactive: Boolean = false,
    val enabled: Boolean = true,
    val selected: Boolean = false,
)

class CardSlots(val content: @Composable ColumnScope.() -> Unit)

typealias CardAppearance = ComposeAppearance<CardProperties, PressState, CardSlots>

@Composable
fun Card(
    modifier: Modifier = Modifier,
    onActivate: (() -> Unit)? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    onHold: (() -> Unit)? = null,
    behavior: ButtonBehavior = PressKernel,
    appearance: CardAppearance = LocalAppearances.current[Appearance.Card],
    content: @Composable ColumnScope.() -> Unit,
) {
    val interactive = onActivate != null || onHold != null
    val studio = LocalSurfaceStudio.current
    if (studio == null) {
        CardBody(modifier, interactive, onActivate, enabled, selected, onHold, behavior, appearance, content)
    } else {
        studio.Element(
            SurfaceCall(
                "Card",
                modifier,
                listOf(SurfaceField.flag("enabled", enabled), SurfaceField.flag("selected", selected)),
                appearance,
                Appearance.Card,
                listOf("content"),
            ),
        ) { edits ->
            CardBody(
                edits.modifier,
                interactive,
                onActivate?.let { edits.action("onActivate", it) },
                edits.flag("enabled", enabled),
                edits.flag("selected", selected),
                onHold,
                behavior,
                edits.appearance(appearance),
                edits.scoped("content", content),
            )
        }
    }
}

@Composable
private fun CardBody(
    modifier: Modifier,
    interactive: Boolean,
    onActivate: (() -> Unit)?,
    enabled: Boolean,
    selected: Boolean,
    onHold: (() -> Unit)?,
    behavior: ButtonBehavior,
    appearance: CardAppearance,
    content: @Composable ColumnScope.() -> Unit,
) {
    val cardProps = CardProperties(interactive = interactive, enabled = enabled, selected = selected)
    if (!interactive) {
        Box(modifier.semantics { if (selected) this.selected = true }, propagateMinConstraints = true) {
            appearance.Content(
                cardProps,
                PressState(),
                LocalThemeSnapshot.current,
                rememberFeedback(pressed = false, focusVisible = false),
                CardSlots(content),
            )
        }
        return
    }
    val pressProps = PressProperties(enabled = enabled, holdable = onHold != null)
    val machine = rememberMachine(behavior, pressProps) { pressed ->
        when (pressed) {
            Activated -> onActivate?.invoke()
            Held -> onHold?.invoke()
        }
    }
    val source = rememberInteractions(machine)
    Box(
        modifier
            .semantics { if (selected) this.selected = true }
            .press(source, enabled, onHold?.let { { machine.send(PressInput.Hold(machine.nextSequence())) } }) {
                machine.send(PressInput.Activate(machine.nextSequence()))
            },
        propagateMinConstraints = true,
    ) {
        val state = machine.state.forced()
        CompositionLocalProvider(LocalPressInteractions provides source) {
            appearance.Content(
                cardProps,
                state,
                LocalThemeSnapshot.current,
                rememberFeedback(state.pressed, state.focusVisible),
                CardSlots(content),
            )
        }
    }
}

val BareCard: CardAppearance = object : CardAppearance {
    @Composable
    override fun Content(
        properties: CardProperties,
        state: PressState,
        theme: ThemeSnapshot,
        feedback: ComposeFeedback,
        slots: CardSlots,
    ) {
        Column { slots.content(this) }
    }
}
