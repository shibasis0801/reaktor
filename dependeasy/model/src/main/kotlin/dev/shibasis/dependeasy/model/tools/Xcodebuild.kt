package dev.shibasis.dependeasy.model.tools

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.apple.AppleHostContract
import dev.shibasis.dependeasy.model.apple.ReleaseCommand
import dev.shibasis.dependeasy.model.apple.ReleasePlan

object Xcodebuild {
    fun cacheSettings(host: AppleHostContract): Map<String, String> = mapOf(
        "COMPILATION_CACHE_ENABLE_CACHING" to if (host.compilationCaching) "YES" else "NO",
        // Xcode 26 generic task caching sandboxes actool so pngcrush fails with EPERM.
        "ENABLE_GENERIC_TASK_CACHING" to "NO",
    )

    fun build(spec: KernelSpec.ReleasePlan, configuration: String, derived: String, archive: String? = null, sourcePackages: String? = null): ReleaseCommand {
        val application = spec.host.targets.single { it.name == spec.host.applicationTarget }
        val arguments = AppleGradle.arguments(spec.host, spec.versionName, spec.buildNumber.toString(), configuration == "Release").joinToString(" ")
        val casLimit = if (spec.host.compilationCaching) "4294967296" else "134217728"
        val environment = mapOf("${application.settingsPrefix}_GRADLE_ARGS" to arguments, "LLVM_CAS_MAX_MAPPING_SIZE" to casLimit)
        val packageArgs = if (sourcePackages != null) listOf("-clonedSourcePackagesDirPath", sourcePackages) else emptyList()
        val tokens = listOf("xcodebuild", "-jobs", spec.host.buildJobs.coerceAtLeast(1).toString(), "-project", "${spec.xcodeDirectory}/${spec.xcodeProject}", "-scheme", spec.scheme,
            "-configuration", configuration, "-destination", "generic/platform=iOS", "-derivedDataPath", derived) +
            packageArgs + listOf("MARKETING_VERSION=${spec.versionName}", "CURRENT_PROJECT_VERSION=${spec.buildNumber}") +
            cacheSettings(spec.host).map { (key, value) -> "$key=$value" } + "${application.settingsPrefix}_GRADLE_ARGS=$arguments"
        return ReleaseCommand(".", tokens + if (archive == null) listOf("build") else listOf("-archivePath", archive, "archive"), environment)
    }

    fun export(archive: String, destination: String, options: String): ReleaseCommand = ReleaseCommand(".", listOf(
        "xcodebuild", "-exportArchive", "-archivePath", archive, "-exportPath", destination, "-exportOptionsPlist", options))
}
