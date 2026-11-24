package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import dev.shibasis.reaktor.surface.PressInput
import kotlinx.coroutines.flow.Flow

@Composable
fun rememberInteractions(machine: Machine<*, *, PressInput, *>): MutableInteractionSource = rememberInteractions(machine) { machine.send(it) }

@Composable
internal fun rememberInteractions(vararg owners: Any, send: (PressInput) -> Unit): MutableInteractionSource {
    val inputModes = rememberUpdatedState(LocalInputModeManager.current)
    return remember(*owners) { PressInteractions(send) { inputModes.value.inputMode == InputMode.Keyboard } }
}

private class PressInteractions(
    private val send: (PressInput) -> Unit,
    private val keyboard: () -> Boolean,
) : MutableInteractionSource {
    private val delegate = MutableInteractionSource()
    private val contacts = mutableMapOf<PressInteraction.Press, Long>()
    private var next = 0L

    override val interactions: Flow<Interaction> get() = delegate.interactions

    override suspend fun emit(interaction: Interaction) {
        translate(interaction)
        delegate.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        translate(interaction)
        return delegate.tryEmit(interaction)
    }

    private fun translate(interaction: Interaction) {
        when (interaction) {
            is PressInteraction.Press -> {
                val contact = ++next
                contacts[interaction] = contact
                send(PressInput.Press(contact))
            }
            is PressInteraction.Release -> contacts.remove(interaction.press)?.let { send(PressInput.Release(it)) }
            is PressInteraction.Cancel -> contacts.remove(interaction.press)?.let { send(PressInput.Cancel(it)) }
            is FocusInteraction.Focus -> send(PressInput.Focus(true, keyboard()))
            is FocusInteraction.Unfocus -> send(PressInput.Focus(false, false))
            is HoverInteraction.Enter -> send(PressInput.Hover(true))
            is HoverInteraction.Exit -> send(PressInput.Hover(false))
        }
    }
}

/**
 * The presses, focus and hover of the Surface control an appearance is drawing (a [Button], a
 * [ListRow], an item of [Tabs], a [RadioGroup] or a [NavigationBar]), for an appearance that answers them with an
 * indication of its own, such as a ripple, rather than through [ComposeFeedback]. A press's position
 * is relative to the control's whole bounds. Null outside such a control.
 */
val LocalPressInteractions = staticCompositionLocalOf<InteractionSource?> { null }
