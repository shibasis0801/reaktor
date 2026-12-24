package dev.shibasis.reaktor.surface.compose.prototype

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.compose.Badge
import dev.shibasis.reaktor.surface.compose.Button
import dev.shibasis.reaktor.surface.compose.Card
import dev.shibasis.reaktor.surface.compose.Progress
import dev.shibasis.reaktor.surface.compose.Separator
import dev.shibasis.reaktor.surface.compose.Switch
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.foundation.Box
import dev.shibasis.reaktor.surface.compose.foundation.Column
import dev.shibasis.reaktor.surface.compose.foundation.Row
import dev.shibasis.reaktor.surface.compose.foundation.Spacer
import dev.shibasis.reaktor.surface.compose.reaktorElement
import dev.shibasis.reaktor.surface.inkOf
import dev.shibasis.reaktor.surface.prototype.BlueprintDocument
import dev.shibasis.reaktor.surface.prototype.BlueprintEvent
import dev.shibasis.reaktor.surface.prototype.BlueprintNode
import dev.shibasis.reaktor.surface.prototype.BlueprintStyle
import dev.shibasis.reaktor.surface.textRoleOf

/**
 * Renders a portable [BlueprintDocument] natively through real `reaktor-surface-compose`
 * components so prototype screens run at native frame rates on iOS, Android, Desktop, and Web
 * while participating in `LocalSurfaceStudio` and `ReaktorDevTools` inspection.
 */
@Composable
fun SurfaceBlueprint(
    document: BlueprintDocument,
    onEvent: (BlueprintEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    RenderNode(document.root, onEvent, modifier)
}

@Composable
private fun RenderNode(
    node: BlueprintNode,
    onEvent: (BlueprintEvent) -> Unit,
    baseModifier: Modifier = Modifier,
) {
    val nodeModifier = baseModifier.reaktorElement(node.id).applyStyle(node.style)
    when (node.kind) {
        "Column" -> RenderColumn(node, nodeModifier, onEvent)
        "Row" -> RenderRow(node, nodeModifier, onEvent)
        "Box" -> RenderBox(node, nodeModifier, onEvent)
        "Card" -> RenderCard(node, nodeModifier, onEvent)
        "Button" -> RenderButton(node, nodeModifier, onEvent)
        "Text" -> RenderText(node, nodeModifier)
        "Badge" -> RenderBadge(node, nodeModifier, onEvent)
        "Switch" -> RenderSwitch(node, nodeModifier, onEvent)
        "Progress" -> RenderProgress(node, nodeModifier)
        "Separator" -> Separator(nodeModifier)
        "Spacer" -> Spacer(nodeModifier)
        else -> RenderColumn(node, nodeModifier, onEvent)
    }
}

@Composable
private fun RenderColumn(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    val arrangement = if (node.style.spacingDp > 0) Arrangement.spacedBy(node.style.spacingDp.dp) else Arrangement.Top
    Column(modifier = modifier, verticalArrangement = arrangement) {
        RenderChildren(node.children, onEvent)
    }
}

@Composable
private fun RenderRow(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    val arrangement = if (node.style.spacingDp > 0) Arrangement.spacedBy(node.style.spacingDp.dp) else Arrangement.Start
    Row(modifier = modifier, horizontalArrangement = arrangement) {
        RenderChildren(node.children, onEvent)
    }
}

@Composable
private fun RenderBox(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    Box(modifier = modifier) {
        RenderChildren(node.children, onEvent)
    }
}

@Composable
private fun RenderCard(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    val action = node.action
    val onActivate: (() -> Unit)? = action?.let { act -> { onEvent(BlueprintEvent(node.id, act)) } }
    val selected = node.fields["selected"]?.toBooleanStrictOrNull() ?: false
    Card(modifier = modifier, onActivate = onActivate, selected = selected) {
        RenderChildren(node.children, onEvent)
    }
}

@Composable
private fun RenderButton(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    val action = node.action ?: "click"
    val enabled = node.fields["enabled"]?.toBooleanStrictOrNull() ?: true
    val busy = node.fields["busy"]?.toBooleanStrictOrNull() ?: false
    Button(
        onActivate = { onEvent(BlueprintEvent(node.id, action)) },
        modifier = modifier,
        enabled = enabled,
        busy = busy,
    ) {
        if (node.children.isNotEmpty()) {
            RenderChildren(node.children, onEvent)
        } else {
            Text(node.fields["text"].orEmpty())
        }
    }
}

@Composable
private fun RenderText(node: BlueprintNode, modifier: Modifier) {
    Text(
        text = node.fields["text"].orEmpty(),
        modifier = modifier,
        role = node.fields["role"]?.let(::textRoleOf),
        ink = node.fields["ink"]?.let(::inkOf),
        lines = node.fields["lines"]?.toIntOrNull() ?: Int.MAX_VALUE,
    )
}

@Composable
private fun RenderBadge(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    Badge(modifier = modifier) {
        if (node.children.isNotEmpty()) RenderChildren(node.children, onEvent)
        else Text(node.fields["text"].orEmpty())
    }
}

@Composable
private fun RenderSwitch(node: BlueprintNode, modifier: Modifier, onEvent: (BlueprintEvent) -> Unit) {
    val checked = node.fields["checked"]?.toBooleanStrictOrNull() ?: false
    val enabled = node.fields["enabled"]?.toBooleanStrictOrNull() ?: true
    val action = node.action ?: "toggle"
    Switch(
        checked = checked,
        onCheckedChange = { next -> onEvent(BlueprintEvent(node.id, action, next.toString())) },
        modifier = modifier,
        enabled = enabled,
    )
}

@Composable
private fun RenderProgress(node: BlueprintNode, modifier: Modifier) {
    val value = node.fields["value"]?.toFloatOrNull()
    Progress(value = value, modifier = modifier)
}

@Composable
private fun RenderChildren(children: List<BlueprintNode>, onEvent: (BlueprintEvent) -> Unit) {
    for (child in children) {
        key(child.id) {
            RenderNode(child, onEvent)
        }
    }
}

private fun Modifier.applyStyle(style: BlueprintStyle): Modifier {
    var result = this
    if (style.fillWidth) result = result.fillMaxWidth()
    if (style.fillHeight) result = result.fillMaxHeight()
    if (style.paddingDp > 0) result = result.padding(style.paddingDp.dp)
    return result
}
