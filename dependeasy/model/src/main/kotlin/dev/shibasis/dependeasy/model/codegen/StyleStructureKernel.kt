package dev.shibasis.dependeasy.model.codegen

import dev.shibasis.dependeasy.model.style.StyleDebt
import java.io.File

/** One structural craft violation discovered by [StyleStructureKernel]. */
data class StyleStructureViolation(
    val rule: String,
    val path: String,
    val message: String,
) {
    val fingerprint: String
        get() = "$rule|$path"

    override fun toString(): String = "[$rule] $path: $message"
}

/** Policy governing structural craft checks for one Gradle module. */
data class StyleStructurePolicy(
    val moduleName: String,
    val strict: Boolean = false,
    val maxFilesPerPackage: Int = 20,
    val maxTopLevelTypealiasesPerFile: Int = 5,
    val forbiddenPublicTokens: List<String> = emptyList(),
)

/** Outcome of inspecting a module's source tree against [StyleStructurePolicy]. */
data class StyleStructureReport(
    val violations: List<StyleStructureViolation>,
    val baselined: List<StyleStructureViolation>,
    val staleBaselineEntries: List<String>,
) {
    val isClean: Boolean get() = violations.isEmpty()
}

/**
 * Pure structural craft kernel enforcing directory, package, suppression, and public-boundary
 * hygiene derived from `reaktor-exemplar`.
 */
object StyleStructureKernel {
    private val PACKAGE_REGEX = Regex("""^\s*package\s+([A-Za-z0-9_.]+)""")
    private val SUPPRESS_REGEX = Regex("""@(?:file:)?Suppress\b""")
    private val TOP_LEVEL_TYPEALIAS_REGEX = Regex("""^(?:(?:public|internal|private)\s+)?typealias\s+""", RegexOption.MULTILINE)

    fun analyze(
        sourceRoots: List<File>,
        policy: StyleStructurePolicy,
        baseline: Set<String> = emptySet(),
    ): StyleStructureReport {
        val raw = mutableListOf<StyleStructureViolation>()
        val filesByPackage = LinkedHashMap<String, MutableList<String>>()

        for (root in sourceRoots) {
            if (!root.isDirectory) continue
            inspectTree(root, root, policy, raw, filesByPackage)
        }

        for ((pkg, files) in filesByPackage) {
            if (files.size > policy.maxFilesPerPackage) {
                raw += StyleStructureViolation(
                    rule = "PackageFileCeiling",
                    path = pkg,
                    message = "Package '$pkg' contains ${files.size} Kotlin files (max ${policy.maxFilesPerPackage}). " +
                        "Split into focused subpackages (api/, model/, store/, service/, runtime/, ui/).",
                )
            }
        }

        val sorted = raw.sortedWith(compareBy(StyleStructureViolation::rule, StyleStructureViolation::path))
        if (policy.strict) {
            return StyleStructureReport(
                violations = sorted,
                baselined = emptyList(),
                staleBaselineEntries = baseline.sorted(),
            )
        }

        val active = mutableListOf<StyleStructureViolation>()
        val known = mutableListOf<StyleStructureViolation>()
        val matchedKeys = LinkedHashSet<String>()
        for (violation in sorted) {
            if (violation.rule != "CopybaraPublicHygiene" && violation.fingerprint in baseline) {
                known += violation
                matchedKeys += violation.fingerprint
            } else {
                active += violation
            }
        }
        val stale = (baseline - matchedKeys).sorted()
        return StyleStructureReport(active, known, stale)
    }

    fun verify(
        sourceRoots: List<File>,
        policy: StyleStructurePolicy,
        baselineFile: File?,
        resultFile: File,
        onInfo: (String) -> Unit,
        onWarn: (String) -> Unit,
    ) {
        if (policy.strict && baselineFile != null && baselineFile.isFile) {
            throw IllegalStateException(
                "${policy.moduleName} is a strict style canary module and must not carry a baseline file: ${baselineFile.path}",
            )
        }
        val baseline = StyleDebt.structure(baselineFile?.takeIf(File::isFile)?.readText())

        val report = analyze(sourceRoots, policy, baseline)
        if (report.staleBaselineEntries.isNotEmpty()) {
            onWarn(
                "${policy.moduleName} has ${report.staleBaselineEntries.size} stale style baseline entries that can be removed.",
            )
        }
        if (!report.isClean) {
            if (resultFile.exists()) resultFile.delete()
            val details = report.violations.joinToString("\n") { "  $it" }
            throw IllegalStateException(
                "${policy.moduleName} failed Reaktor structural style checks (${report.violations.size} violations):\n$details",
            )
        }
        resultFile.parentFile?.mkdirs()
        val summary = buildString {
            appendLine("verified")
            appendLine("module=${policy.moduleName}")
            appendLine("strict=${policy.strict}")
            appendLine("baselined=${report.baselined.size}")
        }
        resultFile.writeText(summary)
        onInfo("Style structure verified for ${policy.moduleName} (strict=${policy.strict}, baselined=${report.baselined.size})")
    }

    fun writeBaseline(
        sourceRoots: List<File>,
        policy: StyleStructurePolicy,
        baselineFile: File,
        onInfo: (String) -> Unit,
    ) {
        if (policy.strict) {
            throw IllegalStateException(
                "${policy.moduleName} is a strict style canary module and cannot generate a structural baseline.",
            )
        }
        val report = analyze(sourceRoots, policy, emptySet())
        check(report.violations.none { it.rule == "CopybaraPublicHygiene" }) {
            "Public boundary violations cannot be baselined."
        }
        val entries = report.violations.map(StyleStructureViolation::fingerprint).distinct().sorted()
        if (baselineFile.isFile) {
            StyleDebt.checkGrowth(baselineFile.name, StyleDebt.structure(baselineFile.readText()), entries)
        }
        if (entries.isEmpty()) {
            if (baselineFile.isFile) baselineFile.delete()
            onInfo("No structural style debt in ${policy.moduleName}; no baseline needed.")
            return
        }
        baselineFile.parentFile?.mkdirs()
        val content = buildString {
            appendLine("# Pre-existing structural style debt ratcheted for ${policy.moduleName}.")
            appendLine("# Delete entries as packages are split into focused subpackages.")
            entries.forEach(::appendLine)
        }
        baselineFile.writeText(content)
        onInfo("Wrote ${entries.size} structural style baseline entries for ${policy.moduleName}.")
    }

    private fun inspectTree(
        root: File,
        current: File,
        policy: StyleStructurePolicy,
        violations: MutableList<StyleStructureViolation>,
        filesByPackage: MutableMap<String, MutableList<String>>,
    ) {
        val children = current.listFiles().orEmpty().sortedBy(File::getName)
        if (current != root) {
            val relPath = current.relativeTo(root).path.replace('\\', '/')
            if (current.isDirectory) {
                if (current.name.contains('.')) {
                    violations += StyleStructureViolation(
                        rule = "LiteralDottedDirectory",
                        path = relPath,
                        message = "Literal dotted package directory '${current.name}' breaks IDE hierarchy. Use nested folders.",
                    )
                }
                if (children.isEmpty()) {
                    violations += StyleStructureViolation(
                        rule = "EmptySourceDirectory",
                        path = relPath,
                        message = "Empty source directory leaves zombie folders in IDE navigation. Delete it.",
                    )
                }
            }
        }

        for (child in children) {
            if (child.isDirectory) {
                inspectTree(root, child, policy, violations, filesByPackage)
            } else if (child.extension == "kt") {
                inspectKotlinFile(root, child, policy, violations, filesByPackage)
            }
        }
    }

    private fun inspectKotlinFile(
        root: File,
        file: File,
        policy: StyleStructurePolicy,
        violations: MutableList<StyleStructureViolation>,
        filesByPackage: MutableMap<String, MutableList<String>>,
    ) {
        val relPath = file.relativeTo(root).path.replace('\\', '/')
        val text = file.readText()

        val pkg = PACKAGE_REGEX.find(text)?.groupValues?.get(1)
        if (pkg != null) {
            filesByPackage.getOrPut(pkg) { mutableListOf() }.add(relPath)
        }

        val aliasCount = TOP_LEVEL_TYPEALIAS_REGEX.findAll(text).count()
        if (aliasCount > policy.maxTopLevelTypealiasesPerFile) {
            violations += StyleStructureViolation(
                rule = "PassThroughAliasFile",
                path = relPath,
                message = "File declares $aliasCount top-level typealiases (max ${policy.maxTopLevelTypealiasesPerFile}). " +
                    "Import canonical types directly instead of re-exporting alias facades.",
            )
        }

        if (policy.strict && SUPPRESS_REGEX.containsMatchIn(text)) {
            violations += StyleStructureViolation(
                rule = "StrictNoSuppress",
                path = relPath,
                message = "Strict canary module '${policy.moduleName}' forbids @Suppress / @file:Suppress annotations.",
            )
        }

        if (policy.forbiddenPublicTokens.isNotEmpty()) {
            val lower = text.lowercase()
            for (token in policy.forbiddenPublicTokens) {
                if (token.isNotBlank() && lower.contains(token.lowercase())) {
                    violations += StyleStructureViolation(
                        rule = "CopybaraPublicHygiene",
                        path = relPath,
                        message = "Public module '${policy.moduleName}' references a forbidden private token.",
                    )
                }
            }
        }
    }
}
