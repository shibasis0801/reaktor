package dev.shibasis.reaktor.surface.compose.prototype

import androidx.compose.runtime.mutableStateMapOf

/**
 * Compose Snapshot-backed functional group key registry populated by dev-only
 * `HotReloadGroupKeyLoweringPass` instrumentation in `reaktor-compiler-plugin`.
 *
 * Each instrumented `@Composable` reports its structural body hash on entry and observes
 * its per-symbol invalidation epoch. When JVMTI / DCEVM redefines a class in place, only
 * symbols belonging to redefined classes have their epoch incremented so unaffected sibling
 * composables retain their `remember {}` state.
 */
object LiveReloadKeyRegistry {
    private val groupKeys = mutableStateMapOf<String, Int>()
    private val epochs = mutableStateMapOf<String, Int>()

    /**
     * Records the current functional group [key] for [symbol] and subscribes the active
     * composition scope to selective invalidations of [symbol].
     */
    fun enterGroup(key: Int, symbol: String): Int {
        if (groupKeys[symbol] != key) {
            groupKeys[symbol] = key
        }
        return epochs[symbol] ?: 0
    }

    fun keyFor(symbol: String): Int? = groupKeys[symbol]

    fun epochFor(symbol: String): Int = epochs[symbol] ?: 0

    fun recordedSymbols(): Set<String> = groupKeys.keys.toSet()

    fun invalidateSymbol(symbol: String) {
        epochs[symbol] = (epochs[symbol] ?: 0) + 1
    }

    /**
     * Selectively invalidates every recorded composable symbol matching any of [classNames]
     * (either exact class/package prefix or Kotlin file facade `<Class>Kt` prefix).
     */
    fun invalidateClasses(classNames: Set<String>): Int {
        if (classNames.isEmpty()) return 0
        val prefixes = classNames.mapTo(LinkedHashSet()) { raw ->
            val clean = raw.substringBefore('$')
            if (clean.endsWith("Kt")) clean.substringBeforeLast('.', "") else clean
        }
        var invalidated = 0
        for (symbol in groupKeys.keys.toList()) {
            val matches = classNames.any { cls ->
                symbol.startsWith("$cls.") || symbol == cls
            } || prefixes.any { pkg ->
                pkg.isNotEmpty() && symbol.startsWith("$pkg.")
            }
            if (matches) {
                epochs[symbol] = (epochs[symbol] ?: 0) + 1
                invalidated++
            }
        }
        return invalidated
    }

    fun invalidateAll(): Int {
        val keys = groupKeys.keys.toList()
        for (symbol in keys) {
            epochs[symbol] = (epochs[symbol] ?: 0) + 1
        }
        return keys.size
    }

    fun clear() {
        groupKeys.clear()
        epochs.clear()
    }
}
