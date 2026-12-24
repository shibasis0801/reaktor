package dev.shibasis.reaktor.web.theme

import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.toCssVariables
import kotlin.math.roundToInt

const val DEFAULT_THEME_CSS_PREFIX: String = "--surface"

/**
 * Defaults for CSS custom property injection into [dev.shibasis.reaktor.web.ReaktorWebView] documents.
 */
object WebThemeCssDefaults {
    const val Prefix: String = DEFAULT_THEME_CSS_PREFIX
}

/**
 * Safe-area insets in CSS pixels (density-independent points) mirrored into embedded documents
 * as `<prefix>-safe-top`, `<prefix>-safe-bottom`, `<prefix>-safe-left`, and `<prefix>-safe-right`.
 */
data class WebSafeAreaInsets(
    val top: Float = 0f,
    val bottom: Float = 0f,
    val left: Float = 0f,
    val right: Float = 0f,
) {
    companion object {
        val Zero: WebSafeAreaInsets = WebSafeAreaInsets()
    }
}

/**
 * Builds the complete map of CSS custom properties for a WebView `:root` element from [theme]
 * and [safeArea], using [prefix] (default `--surface`).
 */
fun buildWebThemeCssVariables(
    theme: ThemeSnapshot,
    safeArea: WebSafeAreaInsets = WebSafeAreaInsets.Zero,
    prefix: String = DEFAULT_THEME_CSS_PREFIX,
): Map<String, String> {
    require(CSS_PREFIX_REGEX.matches(prefix)) { "CSS custom property prefix must match --[a-zA-Z0-9_-]+" }
    val variables = LinkedHashMap<String, String>(theme.toCssVariables(prefix))
    variables["$prefix-safe-top"] = formatCssPx(safeArea.top)
    variables["$prefix-safe-bottom"] = formatCssPx(safeArea.bottom)
    variables["$prefix-safe-left"] = formatCssPx(safeArea.left)
    variables["$prefix-safe-right"] = formatCssPx(safeArea.right)
    return variables
}

/**
 * Formats a `:root` CSS rule declaring `color-scheme` and every custom property in [variables].
 */
fun buildWebThemeCssRule(
    variables: Map<String, String>,
    dark: Boolean,
): String = buildString {
    append(":root{color-scheme:")
    append(if (dark) "dark" else "light")
    append(';')
    variables.forEach { (name, value) ->
        append(name)
        append(':')
        append(value)
        append(';')
    }
    append('}')
}

/**
 * Generates an idempotent, NUL-free JavaScript payload that applies [theme] CSS custom properties,
 * safe-area insets, `color-scheme`, and `data-surface-*` attributes to `document.documentElement`,
 * removing any stale keys written by an earlier injection.
 */
fun buildWebThemeInjectionScript(
    theme: ThemeSnapshot,
    safeArea: WebSafeAreaInsets = WebSafeAreaInsets.Zero,
    prefix: String = DEFAULT_THEME_CSS_PREFIX,
): String {
    val variables = buildWebThemeCssVariables(theme, safeArea, prefix)
    val scheme = if (theme.schema.dark) "dark" else "light"
    val jsonObject = encodeJsObject(variables)
    return buildString {
        append("(()=>{const r=document.documentElement;if(!r)return;")
        append("const prev=r.__reaktorThemeKeys||[];")
        append("const next=")
        append(jsonObject)
        append(';')
        append("for(const k of prev){if(!(k in next))r.style.removeProperty(k);}")
        append("for(const[k,v]of Object.entries(next)){r.style.setProperty(k,v);}")
        append("r.__reaktorThemeKeys=Object.keys(next);")
        append("r.style.colorScheme=")
        append(encodeJsString(scheme))
        append(';')
        append("r.dataset.surfaceTheme=")
        append(encodeJsString(theme.id))
        append(';')
        append("r.dataset.surfaceScheme=")
        append(encodeJsString(scheme))
        append(";})();")
    }
}

private val CSS_PREFIX_REGEX = Regex("^--[A-Za-z0-9_-]+$")

private fun formatCssPx(value: Float): String {
    val clamped = if (value.isFinite() && value > 0f) value else 0f
    val hundredths = (clamped * 100f).roundToInt()
    val whole = hundredths / 100
    val remainder = hundredths % 100
    if (remainder == 0) return "${whole}px"
    val fraction = remainder.toString().padStart(2, '0').trimEnd('0')
    return "$whole.${fraction}px"
}

private fun encodeJsObject(entries: Map<String, String>): String = buildString {
    append('{')
    var first = true
    entries.forEach { (key, value) ->
        if (!first) append(',')
        first = false
        append(encodeJsString(key))
        append(':')
        append(encodeJsString(value))
    }
    append('}')
}

private fun encodeJsString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\u0000' -> Unit
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '<' -> append("\\u003c")
            '>' -> append("\\u003e")
            '\u2028' -> append("\\u2028")
            '\u2029' -> append("\\u2029")
            else -> append(ch)
        }
    }
    append('"')
}
