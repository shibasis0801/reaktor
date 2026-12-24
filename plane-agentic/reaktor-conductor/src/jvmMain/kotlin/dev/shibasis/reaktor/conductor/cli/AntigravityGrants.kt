package dev.shibasis.reaktor.conductor.cli

import dev.shibasis.reaktor.conductor.appserver.stopNativeProcess
import dev.shibasis.reaktor.conductor.workspace.service.GitFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * What Antigravity will let this workspace's executor run, read before a turn rather than after.
 *
 * A headless turn cannot answer a permission prompt, so an ungranted command does not pause — it is
 * refused, the turn ends, and the refusal names only the action *kind*. Discovering that costs a
 * full cycle each time, which on a repository where one cycle is a Gradle build is the most
 * expensive way possible to learn that a rule is missing. Asking first costs one cheap subprocess.
 *
 * This reports; it never edits. The grants are the operator's security policy, and a coding agent
 * silently widening them is precisely the thing nobody should be able to do by accident.
 */
object AntigravityGrants {

    /** One `command(...)` rule, as Antigravity prints it. */
    data class Grant(val scope: String, val command: String)

    /**
     * Reads the allow list via the CLI's own answer, so it reflects every scope it merges rather
     * than whichever settings file this code happens to know about.
     */
    fun allowed(binary: String = "agy", timeoutSeconds: Long = 30): List<Grant>? = runCatching {
        val output = Files.createTempFile("antigravity-grants-", ".txt")
        var process: Process? = null
        try {
            process = ProcessBuilder(listOf(binary, "--print=/permissions", "--output-format", "text"))
                .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(output) > 1048576)
                return@runCatching null
            Files.readString(output).lineSequence().mapNotNull { line ->
                // scope <tab> allow <tab> command(git status)
                val parts = line.split('\t')
                if (parts.size < 3 || parts[1].trim() != "allow") return@mapNotNull null
                val rule = parts[2].trim()
                if (!rule.startsWith("command(") || !rule.endsWith(")")) return@mapNotNull null
                Grant(parts[0].trim(), rule.removePrefix("command(").removeSuffix(")"))
            }.toList()
        } finally {
            process?.takeIf { it.isAlive }?.let(::stopNativeProcess)
            Files.deleteIfExists(output)
        }
    }.getOrNull()

    /**
     * Which of [needed] no rule covers.
     *
     * Rules match by prefix on the command line — `command(./gradlew)` covers every Gradle
     * invocation — so a need is met when any grant is a prefix of it at a word boundary. Returns
     * null when the allow list could not be read at all, which is not the same as nothing missing.
     */
    fun missing(needed: List<String>, binary: String = "agy"): List<String>? {
        return missing(needed, allowed(binary) ?: return null)
    }

    private fun missing(needed: List<String>, allowed: List<Grant>): List<String> {
        val grants = allowed.map { it.command }
        return needed.filterNot { need ->
            grants.any { grant -> need == grant || need.startsWith("$grant ") }
        }
    }

    fun expectedFor(workspace: File, writes: Boolean, shared: Boolean = sharesIndex(workspace)): List<String> = buildList {
        addAll(if (shared) listOf("git status --short -- .", "git diff -- .", "git log -- .") else listOf("git status", "git diff", "git log"))
        if (writes) {
            if (!shared) add("git add")
            if (File(workspace, "gradlew").canExecute()) add("./gradlew")
        }
    }

    /** A line an operator can act on, or null when nothing is missing or nothing could be read. */
    fun advisory(workspace: File, writes: Boolean, binary: String = "agy"): String? {
        val shared = sharesIndex(workspace)
        val absent = missing(expectedFor(workspace, writes, shared), allowed(binary, timeoutSeconds = 2) ?: return null)
        if (absent.isEmpty()) return null
        return "Antigravity has no rule for: " + absent.joinToString(", ") + ". A headless turn cannot " +
            "answer a permission prompt, so these are refused rather than asked about. Add them to " +
            "~/.gemini/antigravity-cli/settings.json under permissions.allow as " +
            absent.joinToString(", ") { "command($it)" } + " — rules match by prefix." +
            if (writes && shared) " This product shares one Git index with its sibling products, so no git add rule is suggested: its writes land by their reviewed paths." else ""
    }

    private fun sharesIndex(workspace: File): Boolean = GitFolder.of(workspace)?.prefix?.isNotEmpty() == true
}
