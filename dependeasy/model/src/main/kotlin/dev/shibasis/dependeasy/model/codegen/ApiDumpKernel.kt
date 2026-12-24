package dev.shibasis.dependeasy.model.codegen

import dev.shibasis.dependeasy.model.Targets
import java.io.File

object ApiDumpKernel {
    private const val TargetsPrefix = "// Targets: ["

    private data class Declaration(val scope: String, val line: String) {
        override fun toString() = listOf(scope, line).filter(String::isNotEmpty).joinToString(": ")
    }

    private fun declarations(dump: String): Map<Declaration, Set<String>?> {
        val found = LinkedHashMap<Declaration, Set<String>?>()
        val scopes = ArrayDeque<String>()
        var targets: Set<String>? = null
        dump.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
            when {
                line.startsWith(TargetsPrefix) ->
                    targets = line.removePrefix(TargetsPrefix).substringBefore(']').split(',').map(String::trim).toSet()
                line.startsWith("//") -> targets = null
                line.startsWith("}") -> {
                    scopes.removeLastOrNull()
                    targets = null
                }
                else -> {
                    found[Declaration(scopes.joinToString(" / "), line)] = targets
                    targets = null
                    if (line.substringBefore(" // ").trimEnd().endsWith("{")) scopes.addLast(identity(line))
                }
            }
        }
        return found
    }

    private fun identity(header: String): String = header.substringAfter(" // ", "").ifEmpty {
        header.substringBefore(" // ").removeSuffix("{").trim().split(' ').firstOrNull { '/' in it } ?: header
    }

    fun removals(reference: String, actual: String): List<String> {
        val now = declarations(actual)
        return declarations(reference).mapNotNull { (declaration, targets) ->
            val present = now[declaration]
            when {
                !now.containsKey(declaration) -> "$declaration"
                present != null && targets == null -> "$declaration (now only on ${present.sorted().joinToString()})"
                present != null && targets != null && !present.containsAll(targets) ->
                    "$declaration (no longer on ${(targets - present).sorted().joinToString()})"
                else -> null
            }
        }
    }

    fun additions(reference: String, actual: String): Int {
        val before = declarations(reference)
        return declarations(actual).keys.count { !before.containsKey(it) }
    }

    fun verify(module: String, reference: Map<String, String>, actual: Map<String, String>, result: File,
               lifecycle: (String) -> Unit) {
        result.delete()
        check(reference.isNotEmpty()) {
            "$module is beta and carries no API file: run ./gradlew :$module:updateKotlinAbi and commit its api folder."
        }
        val removed = reference.toSortedMap().flatMap { (file, text) -> removals(text, actual[file].orEmpty()).map { "$file: $it" } }
        check(removed.isEmpty()) {
            (listOf("$module is beta, and a beta API takes additions only. These declarations were removed or changed:") + removed +
                "Restore them: a beta declaration can be deprecated, not removed.").joinToString("\n  ")
        }
        val added = (reference.keys + actual.keys).sumOf { additions(reference[it].orEmpty(), actual[it].orEmpty()) }
        if (added > 0) lifecycle("$module adds $added API ${if (added == 1) "declaration" else "declarations"}; " +
            "./gradlew :$module:updateKotlinAbi records them in its api folder.")
        result.parentFile.mkdirs()
        result.writeText("verified\n")
    }
}
