package dev.shibasis.reaktor.surface.target

enum class AnchorResolution {
    Exact,
    SymbolOnly,
    Inferred,
    Unresolved,
}

/**
 * Portable source provenance linking a rendered surface element or [dev.shibasis.reaktor.surface.ComponentContract]
 * back to its declaring file, line, column, module, and symbol across Studio, Device, Self, and Web targets.
 */
data class SourceAnchor(
    val file: String,
    val line: Int? = null,
    val column: Int? = null,
    val symbol: String? = null,
    val module: String? = null,
    val packageHash: String? = null,
    val resolution: AnchorResolution = defaultResolution(line, symbol),
) {
    init {
        require(file.isNotBlank()) { "SourceAnchor file must not be blank" }
        require(line == null || line > 0) { "SourceAnchor line must be positive when present" }
        require(column == null || column > 0) { "SourceAnchor column must be positive when present" }
    }

    val normalizedFile: String
        get() = normalizeAnchorPath(file)

    val coordinate: String
        get() = buildString {
            append(normalizedFile)
            if (line != null) {
                append(':')
                append(line)
                if (column != null) {
                    append(':')
                    append(column)
                }
            }
        }

    val canonicalId: String
        get() = buildString {
            if (!module.isNullOrBlank()) {
                append(module.trim())
                append("::")
            }
            append(coordinate)
            if (!symbol.isNullOrBlank()) {
                append('#')
                append(symbol.trim())
            }
        }

    fun matchesLocation(other: SourceAnchor): Boolean {
        val pathsMatch = normalizedFile == other.normalizedFile ||
            normalizedFile.endsWith("/${other.normalizedFile}") ||
            other.normalizedFile.endsWith("/$normalizedFile")
        val linesMatch = line == null || other.line == null || line == other.line
        val symbolsMatch = symbol.isNullOrBlank() || other.symbol.isNullOrBlank() || symbol == other.symbol
        return pathsMatch && linesMatch && symbolsMatch
    }

    companion object {
        private fun defaultResolution(line: Int?, symbol: String?): AnchorResolution = when {
            line != null && line > 0 -> AnchorResolution.Exact
            !symbol.isNullOrBlank() -> AnchorResolution.SymbolOnly
            else -> AnchorResolution.Inferred
        }
    }
}

/**
 * Parses canonical (`module::path/File.kt:42:5#Symbol`), Compose/DevTools (`Symbol@path/File.kt:42`),
 * Studio (`path/File.kt:42`), or contract (`path/File.kt#Symbol`) source anchors.
 */
fun parseSourceAnchor(raw: String): SourceAnchor? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val (module, afterModule) = splitModulePrefix(trimmed)
    val (locationPart, explicitSymbol) = splitSymbolPart(afterModule)
    return parseLocationAndSymbol(module, locationPart, explicitSymbol)
}

private fun splitModulePrefix(raw: String): Pair<String?, String> {
    val sep = raw.indexOf("::")
    if (sep <= 0) return null to raw
    val module = raw.substring(0, sep).trim().takeIf(String::isNotEmpty)
    return module to raw.substring(sep + 2).trim()
}

private fun splitSymbolPart(raw: String): Pair<String, String?> {
    val hashIndex = raw.lastIndexOf('#')
    if (hashIndex > 0) {
        val location = raw.substring(0, hashIndex).trim()
        val symbol = raw.substring(hashIndex + 1).trim().takeIf(String::isNotEmpty)
        return location to symbol
    }
    val atIndex = raw.indexOf('@')
    if (atIndex > 0) {
        val symbol = raw.substring(0, atIndex).trim().takeIf(String::isNotEmpty)
        val location = raw.substring(atIndex + 1).trim()
        return location to symbol
    }
    return raw to null
}

private fun parseLocationAndSymbol(module: String?, location: String, symbol: String?): SourceAnchor? {
    if (location.isBlank()) return null
    val parts = location.split(':')
    val (file, line, column) = when (parts.size) {
        1 -> Triple(parts[0], null, null)
        2 -> Triple(parts[0], parts[1].toIntOrNull() ?: return null, null)
        3 -> Triple(parts[0], parts[1].toIntOrNull() ?: return null, parts[2].toIntOrNull() ?: return null)
        else -> return null
    }
    val cleanFile = normalizeAnchorPath(file)
    if (cleanFile.isBlank() || (line != null && line <= 0) || (column != null && column <= 0)) return null
    return SourceAnchor(
        file = cleanFile,
        line = line,
        column = column,
        symbol = symbol,
        module = module,
    )
}

internal fun normalizeAnchorPath(raw: String): String =
    raw.trim().replace('\\', '/').removePrefix("./")
