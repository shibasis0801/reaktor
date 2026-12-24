package dev.shibasis.reaktor.surface.compose.prototype

import androidx.compose.runtime.mutableStateMapOf
import dev.shibasis.reaktor.surface.prototype.LiteralKind
import dev.shibasis.reaktor.surface.prototype.LiveLiteralEntry

/**
 * Compose Snapshot-backed store for dev-only zero-compile live literal overrides.
 *
 * Calls lowered by `reaktor-compiler-plugin` (`LiveLiteralLoweringPass`) read directly from
 * this store so a ~20-byte AST literal patch recomposes affected composables in one frame
 * across Desktop, Web, Android, and iOS without invoking `kotlinc`.
 */
object LiveLiteralStore {
    private val overrides = mutableStateMapOf<String, Any>()
    private val observedKeys = HashSet<String>()

    fun string(key: String, default: String): String {
        recordObserved(key)
        return overrides[key] as? String ?: default
    }

    fun int(key: String, default: Int): Int {
        recordObserved(key)
        return overrides[key] as? Int ?: default
    }

    fun long(key: String, default: Long): Long {
        recordObserved(key)
        return overrides[key] as? Long ?: default
    }

    fun float(key: String, default: Float): Float {
        recordObserved(key)
        return overrides[key] as? Float ?: default
    }

    fun double(key: String, default: Double): Double {
        recordObserved(key)
        return overrides[key] as? Double ?: default
    }

    fun boolean(key: String, default: Boolean): Boolean {
        recordObserved(key)
        return overrides[key] as? Boolean ?: default
    }

    fun isObserved(key: String): Boolean = key in observedKeys

    fun hasObserved(keys: Collection<String>): Boolean =
        keys.isNotEmpty() && keys.all { it in observedKeys }

    private fun recordObserved(key: String) {
        if (key !in observedKeys) observedKeys.add(key)
    }

    fun putString(key: String, value: String) {
        overrides[key] = value
    }

    fun putInt(key: String, value: Int) {
        overrides[key] = value
    }

    fun putLong(key: String, value: Long) {
        overrides[key] = value
    }

    fun putFloat(key: String, value: Float) {
        overrides[key] = value
    }

    fun putDouble(key: String, value: Double) {
        overrides[key] = value
    }

    fun putBoolean(key: String, value: Boolean) {
        overrides[key] = value
    }

    fun applyEntries(entries: List<LiveLiteralEntry>) {
        for (entry in entries) {
            parseEntry(entry)?.let { overrides[entry.key] = it }
        }
    }

    fun remove(key: String) {
        overrides.remove(key)
    }

    fun clear() {
        overrides.clear()
        observedKeys.clear()
    }

    fun snapshot(): Map<String, Any> = overrides.toMap()

    private fun parseEntry(entry: LiveLiteralEntry): Any? = when (entry.kind) {
        LiteralKind.StringValue -> entry.value
        LiteralKind.IntValue -> entry.value.toIntOrNull()
        LiteralKind.LongValue -> entry.value.toLongOrNull()
        LiteralKind.FloatValue -> entry.value.toFloatOrNull()
        LiteralKind.DoubleValue -> entry.value.toDoubleOrNull()
        LiteralKind.BooleanValue -> entry.value.toBooleanStrictOrNull()
    }
}
