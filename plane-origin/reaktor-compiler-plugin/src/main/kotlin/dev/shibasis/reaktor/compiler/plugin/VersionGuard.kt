package dev.shibasis.reaktor.compiler.plugin

import org.jetbrains.kotlin.config.KotlinCompilerVersion

sealed interface VersionCheckResult {
    data class Supported(val detected: String) : VersionCheckResult

    data class Unsupported(
        val detected: String,
        val reason: String,
    ) : VersionCheckResult
}

internal object VersionGuard {
    private const val SUPPORTED_MAJOR = 2
    private const val MIN_MINOR = 2
    private const val MAX_MINOR = 9
    private val VERSION_REGEX = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?.*$")

    fun currentVersion(): String = KotlinCompilerVersion.getVersion() ?: "unknown"

    fun check(version: String = currentVersion()): VersionCheckResult {
        val trimmed = version.trim()
        val match = VERSION_REGEX.matchEntire(trimmed)
            ?: return VersionCheckResult.Unsupported(
                detected = trimmed,
                reason = "Unrecognized Kotlin compiler version '$trimmed'; " +
                    "expected $SUPPORTED_MAJOR.$MIN_MINOR-$SUPPORTED_MAJOR.$MAX_MINOR.x",
            )
        val major = match.groupValues[1].toIntOrNull()
        val minor = match.groupValues[2].toIntOrNull()
        if (major != SUPPORTED_MAJOR || minor == null || minor !in MIN_MINOR..MAX_MINOR) {
            return VersionCheckResult.Unsupported(
                detected = trimmed,
                reason = "Unsupported Kotlin compiler version '$trimmed' for reaktor-compiler-plugin; " +
                    "expected K2 ABI $SUPPORTED_MAJOR.$MIN_MINOR.x..$SUPPORTED_MAJOR.$MAX_MINOR.x",
            )
        }
        return VersionCheckResult.Supported(trimmed)
    }
}
