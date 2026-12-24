package dev.shibasis.dependeasy

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.gradle.testkit.runner.UnexpectedBuildSuccess
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class ExportTrialTest {
    private val contributor = mapOf("GIT_AUTHOR_NAME" to "Contributor", "GIT_AUTHOR_EMAIL" to "contributor@example.com",
        "GIT_COMMITTER_NAME" to "Contributor", "GIT_COMMITTER_EMAIL" to "contributor@example.com")

    private fun git(directory: File, vararg arguments: String, environment: Map<String, String> = emptyMap(), input: String? = null): String {
        val process = ProcessBuilder(listOf("git") + arguments).directory(directory).redirectError(ProcessBuilder.Redirect.INHERIT)
            .apply { environment().putAll(environment) }.start()
        process.outputStream.use { stream -> input?.let { stream.write(it.toByteArray()) } }
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${arguments.joinToString(" ")}")
        return output.trim()
    }

    private fun rootCommit(root: File, path: String) {
        val index = root.resolve(".git/trial.index").apply { delete() }
        val staging = mapOf("GIT_INDEX_FILE" to index.absolutePath)
        git(root, "read-tree", "main", environment = staging)
        val blob = git(root, "hash-object", "-w", "--stdin", input = "A second export.\n")
        git(root, "update-index", "--add", "--cacheinfo", "100644,$blob,$path", environment = staging)
        val commit = git(root, "commit-tree", git(root, "write-tree", environment = staging), "-p", "main", "-m", "A second export", environment = contributor)
        git(root, "update-ref", "refs/heads/main", commit)
        index.delete()
    }

    private fun pullRequest(out: File, repository: String, number: String, kind: String, files: List<String>) {
        val clone = out.resolve("pull-request-$repository-$number")
        if (kind == "again") {
            clone.resolve("PULL_REQUEST_$number.md").appendText("Another change.\n")
            git(clone, "add", "PULL_REQUEST_$number.md")
        } else {
            git(out, "clone", "--quiet", out.resolve("public-$repository.git").absolutePath, clone.absolutePath)
            if (kind == "older" || kind == "merged") git(clone, "checkout", "--quiet", "-B", "work", "origin/main~1")
            when (kind) {
                "change", "older", "merged" -> {
                    files.forEach { clone.resolve(it).appendText("# pull request $number\n") }
                    clone.resolve("PULL_REQUEST_$number.md").writeText("An outside change, number $number.\n")
                    clone.resolve("PULL_REQUEST_$number.bin").writeBytes(ByteArray(256) { it.toByte() })
                    git(clone, "add", "PULL_REQUEST_$number.md", "PULL_REQUEST_$number.bin", *files.toTypedArray())
                }
                "excluded" -> {
                    clone.resolve(".claude/PULL_REQUEST_$number.md").apply { parentFile.mkdirs() }.writeText("An excluded change.\n")
                    git(clone, "add", ".claude/PULL_REQUEST_$number.md")
                }
                "gitlink" -> git(clone, "update-index", "--add", "--cacheinfo", "160000,${git(clone, "rev-parse", "HEAD")},vendor/pull-request-$number")
                "gitmodules" -> {
                    clone.resolve(".gitmodules").appendText("[submodule \"vendor\"]\n\tpath = vendor\n\turl = https://example.com/vendor.git\n")
                    git(clone, "add", ".gitmodules")
                }
                "rename" -> {
                    clone.resolve(".claude").mkdirs()
                    git(clone, "mv", files.single(), ".claude/${files.single().substringAfterLast('/')}")
                }
                else -> error("Unknown pull request kind $kind")
            }
        }
        git(clone, "commit", "--quiet", "-m", "An outside pull request ($kind)", environment = contributor)
        if (kind == "merged") git(clone, "merge", "--quiet", "--no-edit", "origin/main", environment = contributor)
        git(clone, "push", "--quiet", "--force", "origin", "HEAD:refs/pull/$number/head")
    }

    private fun latestPlan(root: File, repository: String) = root.resolve("build/dependeasy/plans/export/$repository")
        .listFiles().orEmpty().filter { it.extension == "json" }.maxByOrNull { it.lastModified() }?.nameWithoutExtension ?: "none"

    private fun cause(result: BuildResult) = result.output.lineSequence().dropWhile { !it.startsWith("Execution failed for task") }
        .firstOrNull { it.startsWith("> ") }?.removePrefix("> ") ?: "no cause in the output"

    @Test fun `export steps run against a trial root when one is named`() {
        val trial = System.getenv("DEPENDEASY_EXPORT_TRIAL_ROOT")
        assumeTrue(trial != null)
        val out = File(requireNotNull(System.getenv("DEPENDEASY_EXPORT_TRIAL_OUT")) { "DEPENDEASY_EXPORT_TRIAL_OUT names the trial's folder" })
        val build = File(requireNotNull(System.getenv("DEPENDEASY_EXPORT_TRIAL_BUILD")) { "DEPENDEASY_EXPORT_TRIAL_BUILD names the build file" })
        val steps = requireNotNull(System.getenv("DEPENDEASY_EXPORT_TRIAL_STEPS")) { "DEPENDEASY_EXPORT_TRIAL_STEPS names the steps" }
            .split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val root = out.resolve("root")
        if (!root.resolve(".git").isDirectory) git(out.apply { mkdirs() }, "clone", "--quiet", "--shared", "--no-checkout", trial, root.absolutePath)
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"root\"\n")
        root.resolve("build.gradle.kts").writeText(build.readText().replace("@OUT@", out.absolutePath))
        val outcome = out.resolve("outcome.txt").apply { writeText("") }
        val unexpected = mutableListOf<String>()
        steps.forEachIndexed { index, step ->
            val words = step.split(' ').filter { it.isNotBlank() }
            val label = "step ${index + 1} $step"
            when (words.first()) {
                "pull-request" -> {
                    pullRequest(out, words[1], words[2], words[3], words.drop(4))
                    outcome.appendText("$label: done\n")
                }
                "root-commit" -> {
                    rootCommit(root, words[1])
                    outcome.appendText("$label: done\n")
                }
                else -> {
                    val refusal = words.first().startsWith("!")
                    val arguments = words.mapIndexed { position, word -> if (position == 0) word.removePrefix("!") else word }
                        .map { word -> word.replace(Regex("@PLAN:([a-z0-9-]+)@")) { latestPlan(root, it.groupValues[1]) } }
                    val runner = gradleRunner().withProjectDir(root).withPluginClasspath()
                        .withArguments(arguments + listOf("--stacktrace", "--no-watch-fs")).forwardOutput()
                    try {
                        val result = if (refusal) runner.buildAndFail() else runner.build()
                        outcome.appendText("step ${index + 1} ${arguments.joinToString(" ")}\n" + result.tasks.joinToString("") { "  ${it.path} ${it.outcome}\n" } +
                            (if (refusal) "  refused: ${cause(result)}\n" else ""))
                    } catch (failure: UnexpectedBuildFailure) {
                        unexpected += "$label failed: ${cause(failure.buildResult)}"
                        outcome.appendText("$label: FAILED ${cause(failure.buildResult)}\n")
                    } catch (success: UnexpectedBuildSuccess) {
                        unexpected += "$label was expected to fail"
                        outcome.appendText("$label: SUCCEEDED, but a refusal was expected\n")
                    }
                }
            }
        }
        assertEquals(emptyList(), unexpected)
    }
}
