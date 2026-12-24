package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.AgentLanding
import dev.shibasis.reaktor.conductor.workspace.review.AgentChurnReport
import dev.shibasis.reaktor.conductor.workspace.review.AgentCodeQuality
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class AgentCodeQualityLayoutTest {
    private val epoch = 1_700_000_000_000L
    private val day = 86_400_000L

    private fun git(directory: File, days: Int, vararg args: String): String {
        val date = "@${(epoch + days * day) / 1000} +0000"
        val process = ProcessBuilder(listOf("git", "-C", directory.path) + args).redirectErrorStream(true)
            .apply { environment().putAll(mapOf("GIT_AUTHOR_DATE" to date, "GIT_COMMITTER_DATE" to date)) }.start()
        val output = process.inputStream.bufferedReader().readText().trim()
        check(process.waitFor() == 0) { output }
        return output
    }

    private fun repository(folder: File) {
        git(folder, 0, "init", "-q")
        git(folder, 0, "config", "user.name", "Fixture")
        git(folder, 0, "config", "user.email", "fixture@example.invalid")
    }

    private fun commit(folder: File, days: Int, subject: String = "Fixture $days"): String {
        git(folder, days, "add", "-A")
        git(folder, days, "commit", "-qm", subject)
        return git(folder, days, "rev-parse", "HEAD")
    }

    private fun <T> fixture(body: (File) -> T): T {
        val dev = Files.createTempDirectory("agent-churn-layout-").toRealPath().toFile()
        try {
            return body(dev)
        } finally {
            dev.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")).canonicalFile)
        }
    }

    private fun seen(report: AgentChurnReport) = report.files.map { file -> listOf(file.path) + file.windows.map { "${it.added} ${it.changed} ${it.reason}" } }

    @Test fun aProductInOneRootRepositoryMeasuresOnlyItsOwnFilesAsItsOwnRepositoryDoes() {
        val answers = listOf(false, true).map { single ->
            fixture { dev ->
                val (bestbuds, reaktor) = listOf("bestbuds", "reaktor").map { File(dev, it).apply { mkdirs() } }
                if (single) repository(dev) else listOf(bestbuds, reaktor).forEach(::repository)
                fun landing(days: Int) = if (single) commit(dev, days) else listOf(reaktor, bestbuds).map { commit(it, days) }.last()
                File(bestbuds, "Source.kt").writeText("baseline\n")
                File(reaktor, "Other.kt").writeText("sibling\n")
                landing(-1)
                File(bestbuds, "Source.kt").writeText("baseline\naddedA\naddedB\naddedC\n")
                File(reaktor, "Other.kt").writeText("sibling\nlanded beside\n")
                val landed = landing(0)
                File(bestbuds, "Source.kt").writeText("baseline\nchangedA\naddedB\naddedC\n")
                commit(if (single) dev else bestbuds, 7)
                File(bestbuds, "Source.kt").writeText("baseline\nchangedA\naddedC\n")
                commit(if (single) dev else bestbuds, 10)
                File(bestbuds, "Source.kt").writeText("baseline\nchangedA\nchangedC\n")
                commit(if (single) dev else bestbuds, 20)
                val asked = mutableListOf<String>()
                val receipt = AgentLanding("candidate", epoch, mapOf(bestbuds.canonicalPath to landed), null)
                val report = AgentCodeQuality.measure(listOf("T1" to receipt), { files -> asked += files.map { File(it).relativeTo(dev).invariantSeparatorsPath }; emptyList() }, epoch + 31 * day)
                seen(report) + listOf(asked)
            }
        }
        assertEquals(listOf(listOf("Source.kt", "3 2 null", "3 3 null"), listOf("bestbuds/Source.kt")), answers.first())
        assertEquals(answers.first(), answers.last(), "one root repository measures the product's own files the same way")
    }

    @Test fun anOlderReceiptIsMeasuredOnTheProductHistoryUntilItsMoveIntoTheRoot() = fixture { dev ->
        repository(dev)
        File(dev, "Source.kt").writeText("baseline\n")
        commit(dev, -1)
        File(dev, "Source.kt").writeText("baseline\naddedA\naddedB\naddedC\n")
        val landed = commit(dev, 0)
        File(dev, "Source.kt").writeText("baseline\nchangedA\naddedB\naddedC\n")
        commit(dev, 7)
        File(dev, "Source.kt").writeText("baseline\nchangedA\naddedC\n")
        commit(dev, 10)
        File(dev, "bestbuds").mkdirs()
        git(dev, 18, "mv", "Source.kt", "bestbuds/Source.kt")
        commit(dev, 18, "bestbuds: move into bestbuds/ for the Reaktor+ root")
        val legacy = git(dev, 18, "rev-parse", "--abbrev-ref", "HEAD")
        git(dev, 19, "switch", "-q", "--orphan", "root")
        File(dev, "README.md").writeText("root\n")
        commit(dev, 19)
        git(dev, 19, "merge", "-q", "--allow-unrelated-histories", "-m", "Reaktor+ root", legacy)
        File(dev, "bestbuds/Source.kt").writeText("baseline\nchangedA\nchangedC\n")
        commit(dev, 25)
        val receipt = AgentLanding("candidate", epoch, mapOf(File(dev, "bestbuds").canonicalPath to landed), null)
        val report = AgentCodeQuality.measure(listOf("T1" to receipt), { emptyList() }, epoch + 31 * day)
        assertEquals(listOf(listOf("Source.kt", "3 2 null", "3 null Window crosses the move into bestbuds/ and is not measured across it")), seen(report))
    }
}
