package dev.shibasis.reaktor.surface.prototype

/**
 * Immutable batch of design token updates streamed in `<16 ms` from `.pen` / `MachineSignal` /
 * `HumanSignal` watchers to Desktop Studio, Web tabs, and connected Android/iOS devices.
 */
data class TokenPatch(
    val themeId: String,
    val revision: Long,
    val tokens: Map<String, String>,
) {
    /**
     * Generates a safe JS snippet applying `--<prefix>-<name>` CSS custom properties on `:root`.
     * Rejects non-identifier keys or unsafe CSS values containing semicolons/newlines/quotes.
     */
    fun toCssVariablesScript(prefix: String = "--surface"): String {
        val safePrefix = prefix.takeIf { CssKeyRegex.matches(it) } ?: "--surface"
        val statements = buildList {
            for ((rawKey, rawValue) in tokens) {
                val cssKey = "$safePrefix-${rawKey.replace('.', '-')}"
                if (!CssKeyRegex.matches(cssKey) || !CssValueRegex.matches(rawValue)) continue
                add("r.setProperty('$cssKey','$rawValue')")
            }
        }
        if (statements.isEmpty()) return ""
        return "(()=>{const r=document.documentElement.style;${statements.joinToString(";")};return true})()"
    }

    companion object {
        const val GLOBAL_THEME = "*"
        private val CssKeyRegex = Regex("^--[A-Za-z0-9_-]{1,96}$")
        private val CssValueRegex = Regex("^[#A-Za-z0-9.,()%\\s/_-]{1,120}$")
    }
}

/**
 * Declares a cross-product preview entrypoint discoverable by Hangar Studio's universal matrix stage.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class ReaktorPreview(
    val id: String = "",
    val title: String = "",
    val product: String = "",
    val states: Array<String> = ["Populated"],
    val themes: Array<String> = ["Light", "Dark"],
    val devices: Array<String> = ["Phone"],
)

/** One cell in a multi-state / multi-theme / multi-device preview matrix. */
data class PreviewMatrixCell(
    val previewId: String,
    val state: String,
    val theme: String,
    val device: String,
) {
    val key: String get() = "$previewId:$state:$theme:$device"
}

/** Declarative specification for expanding a [ReaktorPreview] across state, theme, and device axes. */
data class PreviewMatrixSpec(
    val previewId: String,
    val title: String,
    val product: String,
    val states: List<String> = listOf("Populated"),
    val themes: List<String> = listOf("Light", "Dark"),
    val devices: List<String> = listOf("Phone"),
) {
    fun expand(maxCells: Int = MAX_MATRIX_CELLS): List<PreviewMatrixCell> {
        val cleanStates = states.map(String::trim).filter(String::isNotEmpty).distinct().ifEmpty { listOf("Populated") }
        val cleanThemes = themes.map(String::trim).filter(String::isNotEmpty).distinct().ifEmpty { listOf("Light") }
        val cleanDevices = devices.map(String::trim).filter(String::isNotEmpty).distinct().ifEmpty { listOf("Phone") }
        val result = ArrayList<PreviewMatrixCell>()
        for (device in cleanDevices) {
            for (theme in cleanThemes) {
                for (state in cleanStates) {
                    if (result.size >= maxCells) return result
                    result += PreviewMatrixCell(previewId, state, theme, device)
                }
            }
        }
        return result
    }

    companion object {
        const val MAX_MATRIX_CELLS = 24
    }
}
