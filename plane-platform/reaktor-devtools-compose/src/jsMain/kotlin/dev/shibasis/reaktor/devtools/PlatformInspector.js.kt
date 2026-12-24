package dev.shibasis.reaktor.devtools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
actual fun rememberPlatformInspector(): PlatformInspector? = remember { BrowserDomInspector() }

/**
 * Browser DOM / ARIA platform inspector.
 *
 * Traverses `document.body` to build a bounded [SemanticsNodeFact] tree with bounding rects,
 * ARIA roles, labels, and test IDs, and supports `click`, `focus`, `setText`, and `scroll`.
 */
private class BrowserDomInspector : PlatformInspector {
    private var index: Map<String, dynamic> = emptyMap()

    override suspend fun tree(): List<SemanticsNodeFact> {
        val doc = js("typeof document !== 'undefined' ? document : null") ?: return emptyList()
        val body = doc.body ?: return emptyList()
        val route = runCatching {
            val loc = js("window.location")
            val path = (loc.pathname as? String).orEmpty().ifBlank { "/" }
            val hash = (loc.hash as? String)?.takeIf { it.startsWith("#/") }?.substringBefore('?').orEmpty()
            path + hash
        }.getOrDefault("/")
        val out = ArrayList<SemanticsNodeFact>(128)
        val map = HashMap<String, dynamic>()

        fun appendComposeViewport(hostEl: dynamic, parentId: String, baseDepth: Int) {
            val reader = hostEl.surfacePreview
            if (jsTypeOf(reader) != "function") return
            val hostRect = runCatching { hostEl.getBoundingClientRect() }.getOrNull()
            val ox = (hostRect?.left as? Number)?.toFloat() ?: 0f
            val oy = (hostRect?.top as? Number)?.toFloat() ?: 0f
            val nodes = runCatching { reader().unsafeCast<Array<dynamic>>() }.getOrNull() ?: return
            val idMap = HashMap<String, String>(nodes.size)
            for (node in nodes) {
                if (out.size >= MaxNodes) break
                val rawId = (node.id as? String)?.takeIf { it.isNotBlank() } ?: continue
                val fullId = "compose:$rawId"
                idMap[rawId] = fullId
                val rawParent = node.parent as? String
                val mappedParent = rawParent?.let { idMap[it] } ?: parentId
                val kind = (node.kind as? String).orEmpty().ifBlank { "Element" }
                val x = ox + ((node.x as? Number)?.toFloat() ?: 0f)
                val y = oy + ((node.y as? Number)?.toFloat() ?: 0f)
                val w = (node.width as? Number)?.toFloat() ?: 0f
                val h = (node.height as? Number)?.toFloat() ?: 0f
                val fields = runCatching { node.read?.invoke() }.getOrNull()
                val text = ((fields?.text as? String) ?: (fields?.label as? String)).orEmpty().take(256)
                val source = (node.source as? String).orEmpty().ifBlank { "compose-web" }
                val clickable = kind in setOf("button", "action", "tab", "listrow", "checkbox", "switch", "navigationitem")
                out += SemanticsNodeFact(
                    id = fullId,
                    parentId = mappedParent,
                    depth = baseDepth + 1,
                    role = kind.replaceFirstChar { it.uppercaseChar() },
                    text = text,
                    contentDescription = (fields?.label as? String).orEmpty(),
                    testTag = rawId,
                    route = route,
                    left = x,
                    top = y,
                    right = x + w,
                    bottom = y + h,
                    enabled = true,
                    clickable = clickable,
                    actions = if (clickable) listOf("click") else emptyList(),
                    source = source,
                )
            }
        }

        fun walk(el: dynamic, parentId: String?, depth: Int, path: String) {
            if (out.size >= MaxNodes || depth > 48 || el == null) return
            val tag = (el.tagName as? String)?.lowercase().orEmpty()
            if (tag in setOf("script", "style", "noscript", "meta", "link")) return
            val rect = runCatching { el.getBoundingClientRect() }.getOrNull()
            val left = (rect?.left as? Number)?.toFloat() ?: 0f
            val top = (rect?.top as? Number)?.toFloat() ?: 0f
            val right = (rect?.right as? Number)?.toFloat() ?: 0f
            val bottom = (rect?.bottom as? Number)?.toFloat() ?: 0f
            val surfaceKind = (el.getAttribute("data-surface-kind") as? String)?.takeIf { it.isNotBlank() }
            val role = surfaceKind?.replaceFirstChar { it.uppercaseChar() }
                ?: (el.getAttribute("role") as? String)?.takeIf { it.isNotBlank() }
                ?: when (tag) {
                    "button" -> "Button"
                    "a" -> "Link"
                    "input", "textarea" -> "TextField"
                    "img" -> "Image"
                    "h1", "h2", "h3", "h4", "h5", "h6" -> "Heading"
                    else -> tag
                }
            val typeAttr = (el.getAttribute("type") as? String)?.lowercase().orEmpty()
            val password = tag == "input" && typeAttr == "password"
            val editable = tag == "input" || tag == "textarea" || (el.isContentEditable as? Boolean == true)
            val testTag = (el.getAttribute("data-surface-id") as? String)
                ?: (el.getAttribute("data-reaktor-id") as? String)
                ?: (el.getAttribute("data-testid") as? String)
                ?: (el.getAttribute("data-automation-id") as? String)
                ?: (el.getAttribute("data-surface-pane") as? String)
                ?: (el.id as? String).orEmpty()
            val sourceAnchor = (el.getAttribute("data-surface-anchor") as? String)?.takeIf { it.isNotBlank() }
            val ariaLabel = (el.getAttribute("aria-label") as? String).orEmpty()
            val childCount = (el.children?.length as? Int) ?: 0
            val text = when {
                password -> ""
                childCount == 0 -> (el.textContent as? String)?.trim().orEmpty().take(256)
                else -> ""
            }
            val value = if (password) "" else (el.value as? String).orEmpty()
            val clickable = tag == "button" || tag == "a" || role == "Button" || surfaceKind == "action" || el.onclick != null
            val disabled = (el.disabled as? Boolean == true) || (el.getAttribute("aria-disabled") as? String == "true")
            val focused = doc.activeElement === el
            val heading = tag in setOf("h1", "h2", "h3", "h4", "h5", "h6") || role.equals("heading", ignoreCase = true)

            val id = if (testTag.isNotBlank() && "dom:$testTag" !in map) "dom:$testTag" else path
            map[id] = el
            out += SemanticsNodeFact(
                id = id,
                parentId = parentId,
                depth = depth,
                role = role,
                text = text,
                contentDescription = ariaLabel,
                testTag = testTag,
                route = route,
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                enabled = !disabled,
                focused = focused,
                clickable = clickable,
                scrollable = false,
                editable = editable,
                password = password,
                heading = heading,
                value = value,
                actions = buildList {
                    if (clickable) add("click")
                    if (editable) {
                        add("focus")
                        add("setText")
                    }
                },
                source = sourceAnchor ?: if (surfaceKind != null) "surface-dom" else "dom",
            )
            if (el.getAttribute("data-surface-viewport") == "1") {
                appendComposeViewport(el, id, depth)
            }
            val shadow = el.shadowRoot
            if (shadow != null) {
                val shadowCount = (shadow.children?.length as? Int) ?: 0
                for (s in 0 until shadowCount) {
                    walk(shadow.children[s], id, depth + 1, "$path.s$s")
                }
            }
            for (i in 0 until childCount) {
                walk(el.children[i], id, depth + 1, "$path.$i")
            }
        }
        walk(body, null, 0, "dom0")
        index = map
        return out
    }

    override suspend fun perform(command: AgentCommand): AgentCommandResult? {
        val el = index[command.arguments["id"].orEmpty()]
        return when (command.action) {
            "click" -> {
                if (el == null) return AgentCommandResult(command.id, false, "No element ${command.arguments["id"]}")
                el.click()
                AgentCommandResult(command.id, true, "Clicked ${command.arguments["id"]}")
            }
            "tap" -> {
                val x = command.arguments["x"]?.toDoubleOrNull()
                val y = command.arguments["y"]?.toDoubleOrNull()
                if (x == null || y == null) return AgentCommandResult(command.id, false, "Missing x/y")
                val doc = js("typeof document !== 'undefined' ? document : null")
                val hit = doc?.elementFromPoint(x, y)
                if (hit == null) return AgentCommandResult(command.id, false, "Nothing at ($x, $y)")
                hit.click()
                AgentCommandResult(command.id, true, "Tapped (${x.toInt()}, ${y.toInt()})")
            }
            "back" -> {
                val win = js("typeof window !== 'undefined' ? window : null")
                win?.history?.back()
                AgentCommandResult(command.id, true, "Navigated back")
            }
            "focus" -> {
                if (el == null) return AgentCommandResult(command.id, false, "No element ${command.arguments["id"]}")
                el.focus()
                AgentCommandResult(command.id, true, "Focused ${command.arguments["id"]}")
            }
            "setText" -> {
                if (el == null) return AgentCommandResult(command.id, false, "No element ${command.arguments["id"]}")
                el.value = command.arguments["text"].orEmpty()
                val evt = js("new Event('input', { bubbles: true })")
                el.dispatchEvent(evt)
                AgentCommandResult(command.id, true, "Set text of ${command.arguments["id"]}")
            }
            "scroll" -> {
                val dx = command.arguments["dx"]?.toDoubleOrNull() ?: 0.0
                val dy = command.arguments["dy"]?.toDoubleOrNull() ?: 0.0
                val win = js("typeof window !== 'undefined' ? window : null")
                win?.scrollBy(dx, dy)
                AgentCommandResult(command.id, true, "Scrolled by (${dx.toInt()}, ${dy.toInt()})")
            }
            else -> null
        }
    }
}
