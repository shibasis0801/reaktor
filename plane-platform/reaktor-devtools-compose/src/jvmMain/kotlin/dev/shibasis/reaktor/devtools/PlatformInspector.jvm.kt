@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package dev.shibasis.reaktor.devtools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import java.awt.Component
import java.awt.Container
import java.awt.Window
import javax.accessibility.Accessible
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

@Composable
actual fun rememberPlatformInspector(): PlatformInspector? = remember { DesktopPlatformInspector() }

/**
 * JVM / Compose Desktop platform inspector traversing Compose [ComposeWindow.semanticsOwners]
 * (preserving [ReaktorElementIdKey], testTag, role, text, bounds, and semantic actions) with
 * automatic fallback to Java Accessibility (`AccessibleContext`) for plain Swing/AWT windows.
 */
internal class DesktopPlatformInspector : PlatformInspector {
    private var components: Map<String, Component> = emptyMap()
    private var composeNodes: Map<String, SemanticsNode> = emptyMap()

    override suspend fun tree(): List<SemanticsNodeFact> {
        val out = ArrayList<SemanticsNodeFact>(128)
        val awtIndex = HashMap<String, Component>()
        val semIndex = HashMap<String, SemanticsNode>()
        val action = Runnable {
            val windows = Window.getWindows().filter { it.isShowing }
            windows.forEachIndexed { winIdx, window ->
                if (window is ComposeWindow) {
                    @OptIn(ComposeToolingApi::class)
                    val owners = runCatching { window.semanticsOwners }.getOrNull().orEmpty()
                    if (owners.isNotEmpty()) {
                        owners.forEachIndexed { ownerIdx, owner ->
                            walkCompose(
                                node = owner.unmergedRootSemanticsNode,
                                parentId = null,
                                depth = 0,
                                windowIndex = winIdx,
                                prefix = "c${winIdx}_${ownerIdx}",
                                out = out,
                                index = semIndex,
                            )
                        }
                        return@forEachIndexed
                    }
                }
                val origin = runCatching { window.locationOnScreen }.getOrNull() ?: return@forEachIndexed
                fun walkAwt(comp: Component, parentId: String?, depth: Int, path: String) {
                    if (out.size >= MaxNodes || depth > 48 || !comp.isVisible) return
                    val loc = runCatching { comp.locationOnScreen }.getOrNull()
                    val left = ((loc?.x ?: 0) - origin.x).toFloat()
                    val top = ((loc?.y ?: 0) - origin.y).toFloat()
                    val right = left + comp.width.toFloat()
                    val bottom = top + comp.height.toFloat()
                    val ctx = (comp as? Accessible)?.accessibleContext
                    val role = ctx?.accessibleRole?.toDisplayString().orEmpty().ifBlank { comp::class.simpleName.orEmpty() }
                    val states = ctx?.accessibleStateSet
                    val clickable = ctx?.accessibleAction != null && ctx.accessibleAction.accessibleActionCount > 0
                    val editable = comp is JTextComponent || states?.contains(AccessibleState.EDITABLE) == true
                    val password = ctx?.accessibleRole == AccessibleRole.PASSWORD_TEXT
                    val text = when {
                        password -> ""
                        comp is JTextComponent -> comp.text.orEmpty()
                        else -> ctx?.accessibleName.orEmpty()
                    }
                    awtIndex[path] = comp
                    out += SemanticsNodeFact(
                        id = path,
                        parentId = parentId,
                        depth = depth,
                        role = role,
                        text = text,
                        contentDescription = ctx?.accessibleDescription.orEmpty(),
                        testTag = comp.name.orEmpty(),
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                        enabled = comp.isEnabled,
                        focused = comp.isFocusOwner,
                        clickable = clickable,
                        scrollable = ctx?.accessibleRole == AccessibleRole.SCROLL_PANE,
                        editable = editable,
                        password = password,
                        value = if (password) "" else (comp as? JTextComponent)?.text.orEmpty(),
                        actions = buildList {
                            if (clickable) add("click")
                            if (comp.isFocusable) add("focus")
                            if (editable) add("setText")
                        },
                        source = "desktop-awt",
                        window = winIdx,
                    )
                    if (comp is Container) {
                        comp.components.forEachIndexed { i, child -> walkAwt(child, path, depth + 1, "$path.$i") }
                    }
                }
                walkAwt(window, null, 0, "d$winIdx")
            }
            components = awtIndex
            composeNodes = semIndex
        }
        runCatching {
            if (SwingUtilities.isEventDispatchThread()) action.run()
            else SwingUtilities.invokeAndWait(action)
        }
        return out
    }

    private fun walkCompose(
        node: SemanticsNode,
        parentId: String?,
        depth: Int,
        windowIndex: Int,
        prefix: String,
        out: MutableList<SemanticsNodeFact>,
        index: MutableMap<String, SemanticsNode>,
    ) {
        if (out.size >= MaxNodes || depth > 64) return
        val cfg = node.config
        val reaktorId = cfg.getOrNull(ReaktorElementIdKey).orEmpty()
        val testTag = cfg.getOrNull(SemanticsProperties.TestTag).orEmpty()
        val stableId = when {
            reaktorId.isNotBlank() && reaktorId !in index -> reaktorId
            testTag.isNotBlank() && testTag !in index -> testTag
            else -> "$prefix:${node.id}"
        }
        val password = cfg.getOrNull(SemanticsProperties.Password) != null
        val editable = cfg.getOrNull(SemanticsActions.SetText) != null || cfg.getOrNull(SemanticsProperties.EditableText) != null
        val text = if (password) "" else cfg.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()
        val value = if (password) "" else cfg.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
        val contentDescription = cfg.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ").orEmpty()
        val role = cfg.getOrNull(SemanticsProperties.Role)?.toString().orEmpty().ifBlank {
            when {
                editable -> "TextField"
                cfg.getOrNull(SemanticsActions.OnClick) != null -> "Button"
                cfg.getOrNull(SemanticsProperties.Heading) != null -> "Heading"
                text.isNotBlank() -> "Text"
                else -> "Container"
            }
        }
        val bounds = runCatching { node.boundsInRoot }.getOrNull()
        val clickable = cfg.getOrNull(SemanticsActions.OnClick) != null
        val scrollable = cfg.getOrNull(SemanticsActions.ScrollBy) != null
        val enabled = cfg.getOrNull(SemanticsProperties.Disabled) == null
        val focused = cfg.getOrNull(SemanticsProperties.Focused) == true
        val heading = cfg.getOrNull(SemanticsProperties.Heading) != null
        val selected = cfg.getOrNull(SemanticsProperties.Selected)
        val actions = buildList {
            if (clickable) add("click")
            if (cfg.getOrNull(SemanticsActions.RequestFocus) != null) add("focus")
            if (cfg.getOrNull(SemanticsActions.SetText) != null) add("setText")
            if (scrollable) add("scroll")
        }
        index[stableId] = node
        if (testTag.isNotBlank()) index.putIfAbsent(testTag, node)
        out += SemanticsNodeFact(
            id = stableId,
            parentId = parentId,
            depth = depth,
            role = role,
            text = text.take(256),
            contentDescription = contentDescription.take(256),
            testTag = testTag.ifBlank { reaktorId },
            left = bounds?.left ?: 0f,
            top = bounds?.top ?: 0f,
            right = bounds?.right ?: 0f,
            bottom = bounds?.bottom ?: 0f,
            enabled = enabled,
            focused = focused,
            clickable = clickable,
            scrollable = scrollable,
            editable = editable,
            password = password,
            heading = heading,
            selected = selected == true,
            value = value.take(256),
            actions = actions,
            source = "desktop-compose",
            window = windowIndex,
        )
        node.children.forEach { child ->
            walkCompose(child, stableId, depth + 1, windowIndex, prefix, out, index)
        }
    }

    override suspend fun perform(command: AgentCommand): AgentCommandResult? {
        val targetId = command.arguments["id"].orEmpty()
        val composeNode = composeNodes[targetId]
        if (composeNode != null) {
            return performCompose(command, targetId, composeNode)
        }
        val target = components[targetId]
        return when (command.action) {
            "click" -> {
                val acc = (target as? Accessible)?.accessibleContext?.accessibleAction
                if (acc != null && acc.accessibleActionCount > 0) {
                    var ok = false
                    runCatching {
                        SwingUtilities.invokeAndWait { ok = acc.doAccessibleAction(0) }
                    }
                    AgentCommandResult(command.id, ok, if (ok) "Clicked $targetId" else "Click refused")
                } else {
                    AgentCommandResult(command.id, false, "Element $targetId has no accessible click action")
                }
            }
            "focus" -> {
                if (target == null) return AgentCommandResult(command.id, false, "No element $targetId")
                runCatching { SwingUtilities.invokeAndWait { target.requestFocusInWindow() } }
                AgentCommandResult(command.id, true, "Focused $targetId")
            }
            "setText" -> {
                val field = target as? JTextComponent
                    ?: return AgentCommandResult(command.id, false, "Element $targetId is not editable")
                val text = command.arguments["text"].orEmpty()
                runCatching { SwingUtilities.invokeAndWait { field.text = text } }
                AgentCommandResult(command.id, true, "Set text of $targetId")
            }
            else -> null
        }
    }

    private fun performCompose(command: AgentCommand, targetId: String, node: SemanticsNode): AgentCommandResult? {
        val cfg = node.config
        return when (command.action) {
            "click", "activate" -> {
                val action = cfg.getOrNull(SemanticsActions.OnClick)?.action
                    ?: return AgentCommandResult(command.id, false, "Compose node $targetId has no click action")
                var ok = false
                runCatching { SwingUtilities.invokeAndWait { ok = action() } }
                AgentCommandResult(command.id, ok, if (ok) "Clicked $targetId" else "Click refused")
            }
            "focus" -> {
                val action = cfg.getOrNull(SemanticsActions.RequestFocus)?.action
                    ?: return AgentCommandResult(command.id, false, "Compose node $targetId cannot be focused")
                var ok = false
                runCatching { SwingUtilities.invokeAndWait { ok = action() } }
                AgentCommandResult(command.id, ok, if (ok) "Focused $targetId" else "Focus refused")
            }
            "setText" -> {
                val action = cfg.getOrNull(SemanticsActions.SetText)?.action
                    ?: return AgentCommandResult(command.id, false, "Compose node $targetId does not accept text")
                val text = command.arguments["text"].orEmpty()
                var ok = false
                runCatching { SwingUtilities.invokeAndWait { ok = action(AnnotatedString(text)) } }
                AgentCommandResult(command.id, ok, if (ok) "Set text of $targetId" else "SetText refused")
            }
            "scroll" -> {
                val action = cfg.getOrNull(SemanticsActions.ScrollBy)?.action
                    ?: return AgentCommandResult(command.id, false, "Compose node $targetId is not scrollable")
                val dx = command.arguments["dx"]?.toFloatOrNull() ?: 0f
                val dy = command.arguments["dy"]?.toFloatOrNull() ?: 0f
                var ok = false
                runCatching { SwingUtilities.invokeAndWait { ok = action(dx, dy) } }
                AgentCommandResult(command.id, ok, if (ok) "Scrolled $targetId" else "Scroll refused")
            }
            else -> null
        }
    }
}
