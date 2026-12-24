package dev.shibasis.reaktor.surface.compose.preview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.LayoutDirection
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.compose.LocalSourceAnchor
import dev.shibasis.reaktor.surface.compose.LocalSurfaceEnvironment
import dev.shibasis.reaktor.surface.compose.LocalSurfaceStudio
import dev.shibasis.reaktor.surface.compose.LocalSurfaceTokens
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.ModifierSteps
import dev.shibasis.reaktor.surface.compose.StepContext
import dev.shibasis.reaktor.surface.compose.StudioValues
import dev.shibasis.reaktor.surface.compose.SurfaceCall
import dev.shibasis.reaktor.surface.compose.SurfaceEdits
import dev.shibasis.reaktor.surface.compose.SurfaceEnvironment
import dev.shibasis.reaktor.surface.compose.SurfaceEnvironmentProvider
import dev.shibasis.reaktor.surface.compose.SurfaceField
import dev.shibasis.reaktor.surface.compose.SurfaceStudio
import dev.shibasis.reaktor.surface.compose.prototype.LiveTokenStore
import dev.shibasis.reaktor.surface.compose.target.StudioTarget
import dev.shibasis.reaktor.surface.prototype.TokenPatch
import dev.shibasis.reaktor.surface.textRoleOf
import dev.shibasis.reaktor.surface.token
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event

/**
 * Exposes live Compose Web Surface controls to Hangar Studio without needing an accessibility DOM.
 *
 * - On loopback origins (`http://localhost|127.0.0.1|[::1]`): enables full live inspection,
 *   visual field overrides, environment overrides (theme/RTL/textScale/reducedMotion), and live tokens.
 * - On non-loopback origins (dev/staging/production `https://`): attaches in strictly read-only,
 *   PII-scrubbed inspection mode (no writes, no actions, no input/secret values) so Studio can
 *   inspect deployed Surface apps cleanly instead of seeing an empty `<canvas>`.
 * - Composes cleanly with any outer [LocalSurfaceStudio] (e.g. `ReaktorDevTools` `StudioTarget`).
 */
@Composable
fun BrowserPreview(host: HTMLElement, content: @Composable () -> Unit) {
    if (window.top != window) return content()
    val local = window.location.protocol == "http:" && window.location.hostname in loopbackHosts
    val readOnly = !local
    val outerStudio = LocalSurfaceStudio.current
    val baseEnv = LocalSurfaceEnvironment.current
    val themeSnapshot = LocalThemeSnapshot.current
    var envOverride by remember(host) { mutableStateOf<SurfaceEnvironment?>(null) }
    val preview = remember(host, readOnly, outerStudio) {
        BrowserStudio(
            readOnly = readOnly,
            delegate = outerStudio,
            changed = { host.dispatchEvent(Event("surface-preview-change")) },
        )
    }
    DisposableEffect(host, preview, readOnly, themeSnapshot) {
        host.asDynamic().surfacePreview = { preview.visible() }
        host.asDynamic().surfaceMeta = {
            val meta = js("({})")
            meta.kind = "compose-web"
            meta.readOnly = readOnly
            meta.theme = envOverride?.theme ?: themeSnapshot.id
            meta.scheme = if (themeSnapshot.schema.dark) "dark" else "light"
            meta.route = currentBrowserRoute()
            meta.nodeCount = preview.visibleCount()
            meta.truncated = preview.isTruncated()
            meta.textScale = (envOverride?.textScale ?: baseEnv.textScale).toDouble()
            meta.rightToLeft = (envOverride?.layoutDirection ?: baseEnv.layoutDirection) == LayoutDirection.Rtl
            meta.reducedMotion = envOverride?.reducedMotion ?: baseEnv.reducedMotion
            meta
        }
        host.asDynamic().surfaceEnv = { patch: dynamic ->
            if (readOnly || patch == null) {
                false
            } else {
                val base = envOverride ?: baseEnv
                val nextScale = (patch.textScale as? Number)?.toFloat()?.coerceIn(0.75f, 2.0f) ?: base.textScale
                val nextDir = when (patch.rightToLeft as? Boolean) {
                    true -> LayoutDirection.Rtl
                    false -> LayoutDirection.Ltr
                    null -> base.layoutDirection
                }
                val nextReduced = (patch.reducedMotion as? Boolean) ?: base.reducedMotion
                val nextTheme = (patch.theme as? String)?.takeIf { it.isNotBlank() } ?: base.theme
                val rawTokens = patch.tokens
                if (rawTokens != null && jsTypeOf(rawTokens) == "object") {
                    val themeKey = nextTheme ?: TokenPatch.GLOBAL_THEME
                    val keys = js("Object.keys(rawTokens)").unsafeCast<Array<String>>()
                    for (k in keys) {
                        val v = rawTokens[k] as? String ?: continue
                        LiveTokenStore.put(themeKey, k, v)
                    }
                }
                envOverride = base.copy(
                    textScale = nextScale,
                    layoutDirection = nextDir,
                    reducedMotion = nextReduced,
                    theme = nextTheme,
                )
                host.dispatchEvent(Event("surface-preview-change"))
                true
            }
        }
        host.asDynamic().surfaceEnvReset = {
            envOverride = null
            LiveTokenStore.clear()
            host.dispatchEvent(Event("surface-preview-change"))
            true
        }
        host.setAttribute("data-surface-viewport", "1")
        host.setAttribute("data-surface-readonly", if (readOnly) "1" else "0")
        onDispose {
            host.removeAttribute("data-surface-viewport")
            host.removeAttribute("data-surface-readonly")
            host.asDynamic().surfacePreview = null
            host.asDynamic().surfaceMeta = null
            host.asDynamic().surfaceEnv = null
            host.asDynamic().surfaceEnvReset = null
        }
    }
    val activeEnv = envOverride
    CompositionLocalProvider(LocalSurfaceStudio provides preview) {
        if (activeEnv != null) {
            SurfaceEnvironmentProvider(activeEnv, content)
        } else {
            content()
        }
    }
}

private fun currentBrowserRoute(): String {
    val path = window.location.pathname.ifBlank { "/" }
    val hash = window.location.hash.takeIf { it.startsWith("#/") }?.substringBefore('?').orEmpty()
    return path + hash
}

private const val MAX_LAYERS = 512
private const val MAX_TEXT = 512
private const val MAX_NUMBER = 10_000
private const val EXCLUDED_PARENT = ""
private val loopbackHosts = setOf("localhost", "127.0.0.1", "[::1]")
private val Parent = compositionLocalOf<String?> { null }
private val Depth = compositionLocalOf { 0 }

private val identifier = Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,83}")
private val kindPattern = Regex("[a-z][a-z0-9-]{0,55}")
private val inputKind = Regex("input|textfield|textarea|textbox|password|credential|otpfield", RegexOption.IGNORE_CASE)
private val privateIdentifier = Regex(
    """password|credential|secret|private|authorization|(?:auth|access|refresh)[_.-]?token|""" +
        """(?:^|[._:~-])otp(?:$|[._:~-])|(?:^|[._~-])\d{7,}(?:$|[._~-])""",
    RegexOption.IGNORE_CASE,
)
private val privateText = Regex(
    """[^\s@]+@[^\s@]+\.[^\s@]+|(?:\d[\s().-]*){7,}|\bbearer\s+|""" +
        """(?:password|token|secret|otp)\s*[:=]|[a-zA-Z0-9_-]{32,}""",
    RegexOption.IGNORE_CASE,
)

private fun isExcluded(parent: String?, id: String, kind: String): Boolean =
    parent == EXCLUDED_PARENT || !identifier.matches(id) || privateIdentifier.containsMatchIn(id) ||
        !kindPattern.matches(kind.lowercase()) || inputKind.containsMatchIn(kind) ||
        privateIdentifier.containsMatchIn(kind)

private class BrowserStudio(
    private val readOnly: Boolean,
    private val delegate: SurfaceStudio?,
    private val changed: () -> Unit,
) : SurfaceStudio {
    private val target = delegate ?: StudioTarget("browser", "Browser")
    private val controls = linkedSetOf<Control>()

    fun visibleCount(): Int = controls.count { it.visible }

    fun isTruncated(): Boolean = visibleCount() > MAX_LAYERS

    /**
     * Emits up to [MAX_LAYERS] visible controls in strict parent-before-child topological order
     * so receivers never reject a valid tree due to orphan ordering or +1 overflow drops.
     */
    fun visible(): Array<dynamic> {
        val visibleById = LinkedHashMap<String, Control>()
        for (control in controls) {
            if (control.visible && control.id !in visibleById) {
                visibleById[control.id] = control
            }
        }
        val ordered = ArrayList<dynamic>(minOf(visibleById.size, MAX_LAYERS))
        val emitted = HashSet<String>(minOf(visibleById.size, MAX_LAYERS))
        val sorted = visibleById.values.sortedBy { it.depth }
        for (control in sorted) {
            if (ordered.size >= MAX_LAYERS) break
            // Repair broken parent pointers when an ancestor is invisible or truncated
            val effectiveParent = control.parent?.takeIf { it in emitted }
            if (control.node.parent != effectiveParent) control.node.parent = effectiveParent
            emitted.add(control.id)
            ordered.add(control.node)
        }
        return ordered.toTypedArray()
    }

    @Composable
    override fun Element(call: SurfaceCall, render: @Composable (SurfaceEdits) -> Unit) {
        val parent = Parent.current
        val density = LocalDensity.current.density
        val hash = currentCompositeKeyHashCode
        val anchor = LocalSourceAnchor.current
        val id = call.elementId ?: call.modifier.tag() ?: "${call.kind.lowercase()}-${hash.toULong().toString(36)}"
        if (isExcluded(parent, id, call.kind)) {
            CompositionLocalProvider(Parent provides EXCLUDED_PARENT) { target.Element(call, render) }
            return
        }
        val depth = Depth.current
        val control = remember(id, parent, call.kind, depth, readOnly) {
            Control(id, parent, call.kind, depth, readOnly, anchor?.canonicalId, changed)
        }
        val context = StepContext(null, LocalSurfaceTokens.current)
        Track(control, visualFields(call, context))
        CompositionLocalProvider(Parent provides id, Depth provides depth + 1) {
            target.Element(call) { edits ->
                val overrides = if (readOnly) emptyMap() else control.overrides
                val patched = if (overrides.isEmpty()) edits.modifier else ModifierSteps.apply(edits.modifier, overrides, context)
                render(object : SurfaceEdits by edits {
                    override val modifier = patched.onGloballyPositioned {
                        control.position(it.boundsInRoot(), density)
                    }
                    override fun value(field: String): String? = overrides[field] ?: edits.value(field)
                })
            }
        }
    }

    @Composable
    private fun Track(control: Control, fields: List<Visual>) {
        SideEffect { control.bind(fields) }
        DisposableEffect(control) {
            controls.add(control)
            changed()
            onDispose {
                controls.remove(control)
                changed()
            }
        }
    }
}

private val sizeFields = setOf(
    "width", "height", "paddingTop", "paddingRight", "paddingBottom", "paddingLeft",
    "borderRadius", "fontSize", "lineHeight", "letterSpacing", "gap",
    "paddingStart", "paddingEnd", "spacing", "lineSpacing",
)
private val choiceFields = setOf(
    "fontWeight", "textAlign", "alignment", "arrangement", "contentAlignment", "layout", "overflow", "contentScale",
)
private val colorFields = setOf("color", "backgroundColor")
private val hexColor = Regex("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?")
private val units = Regex("(dp|sp|em)$")
private val sizePattern = Regex("""(?:\d+|\d*\.\d+)(?:dp)?""")

private fun validSize(raw: String) = sizePattern.matches(raw) &&
    raw.removeSuffix("dp").toDoubleOrNull()?.let { it in 0.0..MAX_NUMBER.toDouble() } == true

private fun validLines(raw: String) = raw == SurfaceField.Unbounded ||
    raw.toIntOrNull()?.let { it in 1..MAX_NUMBER && it.toString() == raw } == true

private data class Visual(val name: String, val key: String, val value: String, val choices: List<String>) {
    fun accepts(raw: String): Boolean = when (name) {
        "text", "label" -> raw.length <= MAX_TEXT && '\u0000' !in raw && !privateText.containsMatchIn(raw)
        "lines" -> validLines(raw)
        in colorFields -> hexColor.matches(raw)
        "alpha", "opacity" -> raw.toFloatOrNull()?.let { it in 0f..1f } == true
        in sizeFields -> validSize(raw)
        else -> acceptsChoice(raw)
    }

    private fun acceptsChoice(raw: String) = when (name) {
        "ink" -> raw.isEmpty() || Ink.entries.any { it.name == raw }
        "role" -> raw.isEmpty() || textRoleOf(raw)?.token == raw
        "softWrap" -> raw == "true" || raw == "false"
        else -> name in choiceFields && raw in choices
    }

    fun display() = if (name in sizeFields) value.replace(units, "") else value

    fun encoded(raw: String) =
        if (name in sizeFields) raw.replace(units, "") + units.find(value)?.value.orEmpty() else raw
}

private fun visualName(step: String, arg: String) = when (step) {
    "width", "height", "size" -> arg
    "padding" -> "padding" + arg.replaceFirstChar { it.uppercase() }
    "background" -> "backgroundColor".takeIf { arg == "color" }
    else -> null
}

private fun visualFields(call: SurfaceCall, context: StepContext): List<Visual> {
    val fields = mutableListOf<Visual>()
    fun add(name: String, key: String, raw: String?, choices: List<String> = emptyList()) {
        val color = if (name in colorFields) context.tokens?.colors?.get(raw.orEmpty()) else null
        val field = Visual(name, key, color?.let(StudioValues::color) ?: raw.orEmpty(), choices)
        if (field.accepts(field.display()) && fields.none { it.name == name }) fields.add(field)
    }
    call.fields.filter { it.editable }.forEach { add(it.name, it.name, it.value, it.choices) }
    for (step in ModifierSteps.read(call.modifier, context).filter { it.editable }) {
        for ((arg, value) in step.args) {
            val name = visualName(step.name, arg) ?: continue
            add(name, ModifierSteps.argKey(step, arg), value)
        }
    }
    return fields
}

private class Control(
    val id: String,
    val parent: String?,
    kind: String,
    val depth: Int,
    private val readOnly: Boolean,
    sourceAnchor: String?,
    private val changed: () -> Unit,
) {
    var visible = false
    private var fields = emptyList<Visual>()
    var overrides by mutableStateOf(emptyMap<String, String>())
        private set
    val node: dynamic = js("({})")

    init {
        node.id = id
        node.parent = parent
        node.kind = kind.lowercase()
        if (!sourceAnchor.isNullOrBlank()) node.source = sourceAnchor
        node.readOnly = readOnly
        node.read = {
            val result = js("({})")
            fields.forEach { result[it.name] = it.display() }
            result
        }
        node.preview = { values: dynamic ->
            if (!readOnly && values != null) {
                overrides = buildMap {
                    for (field in fields) {
                        val value = values[field.name] as? String ?: continue
                        if (field.accepts(value)) put(field.key, field.encoded(value))
                    }
                }
            }
        }
    }

    fun bind(next: List<Visual>) {
        if (fields == next) return
        fields = next
        overrides = overrides.filterKeys { key -> next.any { it.key == key } }
        changed()
    }

    fun position(rect: Rect, density: Float) {
        val x = rect.left / density
        val y = rect.top / density
        val width = rect.width / density
        val height = rect.height / density
        val sameSize = node.width == width && node.height == height
        if (sameSize && node.x == x && node.y == y) return
        node.x = x
        node.y = y
        node.width = width
        node.height = height
        visible = width > 0 && height > 0
        changed()
    }
}

private fun Modifier.tag(): String? = foldIn<String?>(null) { previous, element ->
    previous ?: (element as? InspectableValue)?.takeIf { it.nameFallback == "testTag" }?.let { tag ->
        tag.inspectableElements.firstOrNull { it.name == "tag" }?.value as? String ?: tag.valueOverride as? String
    }
}
