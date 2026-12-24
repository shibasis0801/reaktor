package dev.shibasis.reaktor.surface.compose

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.shibasis.reaktor.surface.DisclosureInput
import dev.shibasis.reaktor.surface.DisclosureKernel
import dev.shibasis.reaktor.surface.PartKey

@Composable
fun Dialog(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    behavior: DisclosureBehavior = DisclosureKernel,
    content: @Composable DialogScope.() -> Unit,
) {
    val disclosure = rememberDisclosure(expanded, onExpandedChange, enabled, behavior)
    Box(modifier, propagateMinConstraints = true) { DialogScope(disclosure, dismissOutside = true).content() }
}

@Composable
fun AlertDialog(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    behavior: DisclosureBehavior = DisclosureKernel,
    content: @Composable DialogScope.() -> Unit,
) {
    val disclosure = rememberDisclosure(expanded, onExpandedChange, enabled, behavior)
    Box(modifier, propagateMinConstraints = true) { DialogScope(disclosure, dismissOutside = false).content() }
}

@Composable
fun InlineDialog(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    scrim: Color = Color.Black.copy(alpha = 0.4f),
    content: @Composable () -> Unit,
) {
    if (!expanded) return
    val change by rememberUpdatedState(onExpandedChange)
    Box(modifier.onEscape { change(false) }, propagateMinConstraints = true) {
        Box(Modifier.fillMaxSize().background(scrim).pointerInput(Unit) { detectTapGestures { change(false) } })
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.pointerInput(Unit) { detectTapGestures { } }) { content() }
        }
    }
}

@Stable
class DialogScope internal constructor(private val disclosure: Disclosure, private val dismissOutside: Boolean) {
    @Composable
    fun Trigger(
        modifier: Modifier = Modifier,
        appearance: ButtonAppearance = LocalAppearances.current.button,
        content: @Composable () -> Unit,
    ) = disclosure.Trigger(modifier, appearance, content)

    @Composable
    fun Content(
        appearance: PanelAppearance = LocalAppearances.current.dialog,
        scrim: Color = Color.Black.copy(alpha = 0.4f),
        content: @Composable PanelScope.() -> Unit,
    ) {
        val dismiss = { disclosure.machine.send(DisclosureInput.Dismiss) }
        Presence(disclosure.properties.expanded) { exiting, exited ->
            Overlay(modal = !exiting) {
                OverlayBack(enabled = !exiting, onBack = dismiss)
                DialogFrame(scrim, dismissOutside, dismiss, exiting, exited) {
                    disclosure.Panel(appearance, disclosure::initialFocus) {
                        PanelScope(disclosure).content()
                    }
                }
            }
        }
    }
}

@Composable
private fun DialogFrame(
    scrim: Color,
    dismissOutside: Boolean,
    dismiss: () -> Unit,
    exiting: Boolean,
    exited: () -> Unit,
    content: @Composable () -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val motion = surfaceMotion.overlay
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(exiting, reducedMotion) {
        if (!exiting) {
            if (reducedMotion) progress.snapTo(1f) else progress.animateTo(1f, motion.spec())
            return@LaunchedEffect
        }
        try {
            if (reducedMotion) progress.snapTo(0f) else progress.animateTo(0f, motion.spec())
        } finally {
            exited()
        }
    }
    val scrimInteraction = if (exiting) {
        Modifier.clearAndSetSemantics {}
    } else {
        Modifier.pointerInput(dismissOutside) { detectTapGestures { if (dismissOutside) dismiss() } }
    }
    Box(
        Modifier
            .fillMaxSize()
            .onEscape(dismiss)
            .drawBehind { drawRect(scrim.copy(alpha = scrim.alpha * progress.value.coerceIn(0f, 1f))) }
            .then(scrimInteraction),
    ) {
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .graphicsLayer {
                        val value = progress.value.coerceIn(0f, 1f)
                        val scale = DialogMinScale + (1f - DialogMinScale) * value
                        scaleX = scale
                        scaleY = scale
                        alpha = value
                    }
                    .dialogPanelPointer(exiting),
            ) { content() }
        }
    }
}

private fun Modifier.dialogPanelPointer(exiting: Boolean): Modifier =
    then(if (exiting) Modifier.clearAndSetSemantics {} else Modifier)
        .pointerInput(exiting) {
            if (exiting) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                }
            } else {
                detectTapGestures { }
            }
        }

private const val DialogMinScale = 0.94f

@Stable
class PanelScope internal constructor(private val disclosure: Disclosure) {
    @Composable
    fun Close(
        modifier: Modifier = Modifier,
        appearance: ButtonAppearance = LocalAppearances.current.button,
        content: @Composable () -> Unit,
    ) = disclosure.Close(modifier, appearance, content)

    @Composable
    fun Action(
        key: String,
        onActivate: () -> Unit,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        appearance: ButtonAppearance = LocalAppearances.current.button,
        content: @Composable () -> Unit,
    ) = disclosure.Choice(key, onActivate, modifier, enabled, appearance, content)
}

internal fun Disclosure.initialFocus(): PartKey? =
    if (closes.isNotEmpty()) CloseKey else choices.keys.firstOrNull()?.let(::PartKey)
