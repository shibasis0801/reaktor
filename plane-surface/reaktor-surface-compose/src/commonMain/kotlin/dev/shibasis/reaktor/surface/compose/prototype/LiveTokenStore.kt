package dev.shibasis.reaktor.surface.compose.prototype

import androidx.compose.runtime.mutableStateMapOf
import dev.shibasis.reaktor.surface.prototype.TokenPatch

/**
 * Compose Snapshot-backed live token store for `<16 ms` hot-streamed design tokens
 * (`.pen` variables, `MachineSignal`, `HumanSignal`) across Desktop, Web, Android, and iOS.
 */
object LiveTokenStore {
    private val overrides = mutableStateMapOf<String, String>()
    private val revisions = mutableStateMapOf<String, Long>()

    fun apply(patch: TokenPatch) {
        val prefix = keyPrefix(patch.themeId)
        for ((name, value) in patch.tokens) {
            overrides["$prefix$name"] = value
        }
        revisions[patch.themeId] = patch.revision
    }

    fun put(themeId: String, name: String, value: String) {
        overrides["${keyPrefix(themeId)}$name"] = value
    }

    fun get(themeId: String, name: String): String? =
        overrides["${keyPrefix(themeId)}$name"] ?: overrides["${keyPrefix(TokenPatch.GLOBAL_THEME)}$name"]

    fun float(themeId: String, name: String, default: Float): Float =
        get(themeId, name)?.removeSuffix("dp")?.removeSuffix("px")?.toFloatOrNull() ?: default

    fun colorArgb(themeId: String, name: String, default: Long): Long {
        val raw = get(themeId, name)?.trim()?.removePrefix("#") ?: return default
        return when (raw.length) {
            6 -> raw.toLongOrNull(16)?.or(0xFF000000L) ?: default
            8 -> raw.toLongOrNull(16) ?: default
            else -> default
        }
    }

    fun revisionOf(themeId: String): Long = revisions[themeId] ?: 0L

    fun clear(themeId: String? = null) {
        if (themeId.isNullOrBlank()) {
            overrides.clear()
            revisions.clear()
            return
        }
        val prefix = keyPrefix(themeId)
        overrides.keys.filter { it.startsWith(prefix) }.forEach(overrides::remove)
        revisions.remove(themeId)
    }

    private fun keyPrefix(themeId: String): String = "${themeId.ifBlank { TokenPatch.GLOBAL_THEME }}::"
}
