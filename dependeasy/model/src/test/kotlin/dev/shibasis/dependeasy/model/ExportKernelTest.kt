package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.web.ExportAllowance
import dev.shibasis.dependeasy.model.web.ExportBinaries
import dev.shibasis.dependeasy.model.web.ExportCarry
import dev.shibasis.dependeasy.model.web.ExportCommand
import dev.shibasis.dependeasy.model.web.ExportCut
import dev.shibasis.dependeasy.model.web.ExportDeclaration
import dev.shibasis.dependeasy.model.web.ExportFinding
import dev.shibasis.dependeasy.model.web.ExportFirst
import dev.shibasis.dependeasy.model.web.ExportKernel
import dev.shibasis.dependeasy.model.web.ExportLeftOut
import dev.shibasis.dependeasy.model.web.ExportModule
import dev.shibasis.dependeasy.model.web.ExportOutput
import dev.shibasis.dependeasy.model.web.ExportProtocol
import dev.shibasis.dependeasy.model.web.ExportReceipt
import dev.shibasis.dependeasy.model.web.ExportRewrite
import dev.shibasis.dependeasy.planes.Placement
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.Stage
import dev.shibasis.dependeasy.planes.Visibility
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ExportKernelTest {
    @TempDir lateinit var directory: File

    private val isolated = mapOf("GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_NOSYSTEM" to "1",
        "GIT_AUTHOR_NAME" to "Fixture", "GIT_AUTHOR_EMAIL" to "fixture@example.com",
        "GIT_COMMITTER_NAME" to "Fixture", "GIT_COMMITTER_EMAIL" to "fixture@example.com")
    private val home = listOf("", "Users", "someone", "project").joinToString("/")
    private val session = listOf("local", "_", "00000000-1111-2222-3333-444444444444").joinToString("")
    private val thread = listOf("codex", ":", "0123abcd").joinToString("")

    private fun execute(command: ExportCommand): ExportOutput {
        val error = File.createTempFile("export", ".err", directory)
        try {
            val process = ProcessBuilder(command.arguments).directory(command.directory).redirectError(error)
                .apply { environment().putAll(isolated + command.environment) }.start()
            process.outputStream.use { stream -> command.input?.let { stream.write(it.toByteArray()) } }
            val output = process.inputStream.bufferedReader().readText()
            return ExportOutput(process.waitFor(), output, error.readText())
        } finally { error.delete() }
    }

    private fun git(at: File, vararg arguments: String, environment: Map<String, String> = emptyMap(), input: String? = null): String {
        val result = execute(ExportCommand(at, listOf("git") + arguments, environment, input))
        check(result.exit == 0) { "git ${arguments.joinToString(" ")}: ${result.error}" }
        return result.output.trim()
    }

    private fun write(root: File, path: String, text: String) = root.resolve(path).apply { parentFile.mkdirs(); writeText(text) }

    private class Fixture(val root: File, val public: File, val seed: String)

    private fun fixture(): Fixture {
        val root = directory.resolve("root").apply { mkdirs() }
        git(root, "init", "-b", "main")
        write(root, "README.md", "before the move\n")
        write(root, "docs/old.md", "public only\n")
        git(root, "add", "-A")
        git(root, "commit", "-m", "the product before the move")
        val seed = git(root, "rev-parse", "HEAD")
        write(root, ".gitmodules", "[submodule \"reaktor/core/external/lib\"]\n\tpath = reaktor/core/external/lib\n\turl = https://example.com/lib.git\n")
        write(root, "reaktor/.gitmodules", "[submodule \"core/external/lib\"]\n\tpath = core/external/lib\n\turl = https://example.com/lib.git\n")
        write(root, "reaktor/README.md", "Reaktor\n")
        write(root, "reaktor/settings.gradle.kts", "include(\":core\")\ninclude(\":board\")\ninclude(\":secret\")\nincludeBuild(\"dependeasy\")\n")
        write(root, "reaktor/core/build.gradle.kts", "")
        write(root, "reaktor/core/src/Main.kt", "package core\nval home = \"$home\"\n")
        write(root, "reaktor/core/.claude/notes.md", "agent notes\n")
        write(root, "reaktor/plane-views/board/build.gradle.kts", "")
        write(root, "reaktor/secret/build.gradle.kts", "")
        write(root, "reaktor/plans/next.md", "plan\n")
        write(root, "reaktor/.claude/settings.json", "{}\n")
        write(root, "dependeasy/settings.gradle.kts", "rootProject.name = \"dependeasy\"\n")
        write(root, "consumer/App.kt", "package app\n")
        git(root, "add", "-A")
        git(root, "update-index", "--add", "--cacheinfo", "160000,$seed,reaktor/core/external/lib")
        git(root, "commit", "-m", "the move\n\nCo-Authored-By: Helper <helper@example.com>")
        val public = directory.resolve("public.git")
        git(directory, "init", "--bare", "-b", "main", public.absolutePath)
        git(root, "push", public.absolutePath, "$seed:refs/heads/main")
        return Fixture(root, public, seed)
    }

    private fun declaration(fixture: Fixture, allowances: List<ExportAllowance> = emptyList()) = ExportDeclaration(
        repository = "reaktor", url = fixture.public.absolutePath, source = "reaktor", author = "Owner <owner@example.com>", placed = true,
        modules = listOf(ExportModule("core", listOf("core", "plane-origin/core")), ExportModule("board", listOf("board", "plane-views/board"))),
        privateModules = listOf(ExportModule("secret", listOf("secret", "plane-origin/secret"))),
        containers = ExportKernel.Containers, files = listOf("README.md", "settings.gradle.kts"), excludes = listOf("**/.claude/", "plans/"),
        submodules = ".gitmodules", carries = listOf(ExportCarry("dependeasy", "dependeasy")), markers = ExportKernel.DefaultMarkers,
        allowances = allowances, first = ExportFirst(fixture.seed))

    private val copybaraRuns = mutableListOf<List<String>>()

    private fun copybara(command: ExportCommand): ExportOutput {
        copybaraRuns += command.arguments
        val arguments = command.arguments
        val scratch = File(arguments[arguments.indexOf("--git-destination-url") + 1].removePrefix("file://"))
        val origin = command.directory.resolve("origin.git")
        val revision = git(origin, "rev-parse", "refs/heads/export")
        val public = execute(ExportCommand(scratch, listOf("git", "rev-parse", "--verify", "--quiet", "refs/heads/main"))).output.trim().ifEmpty { null }
        val labelled = public?.let { Regex("GitOrigin-RevId: (\\S+)").find(git(scratch, "log", "-1", "--format=%B", it))?.groupValues?.get(1) }
        if ("--last-rev" !in arguments && labelled == revision) return ExportOutput(4, "", "No changes to migrate")
        git(scratch, "fetch", origin.absolutePath, "refs/heads/export")
        val index = mapOf("GIT_INDEX_FILE" to command.directory.resolve("fake.index").absolutePath)
        command.directory.resolve("fake.index").delete()
        git(scratch, "read-tree", "--empty", environment = index)
        listOf("core", "plane-views/board").forEach { git(scratch, "read-tree", "-i", "--prefix=$it/", "$revision:reaktor/$it", environment = index) }
        listOf(".gitmodules", "README.md", "settings.gradle.kts").forEach { path ->
            git(scratch, "update-index", "--add", "--cacheinfo", "100644,${git(scratch, "rev-parse", "$revision:reaktor/$path")},$path", environment = index)
        }
        git(scratch, "read-tree", "-i", "--prefix=dependeasy/", "$revision:dependeasy", environment = index)
        val zero = "0".repeat(40)
        git(scratch, "update-index", "--index-info", environment = index, input = "0 $zero\tcore/.claude/notes.md\n0 $zero\tcore/external/lib\n")
        val tree = git(scratch, "write-tree", environment = index)
        val commit = git(scratch, "commit-tree", tree, *(public?.let { arrayOf("-p", it) } ?: emptyArray()), input = "Export\n\nGitOrigin-RevId: $revision\n")
        git(scratch, "update-ref", "refs/heads/main", commit)
        return ExportOutput(0, "", "")
    }

    private fun gitleaks(command: ExportCommand, report: (String) -> String): ExportOutput {
        val arguments = command.arguments
        val head = arguments.first { it.startsWith("--log-opts=") }.substringAfter("..")
        File(arguments.first { it.startsWith("--report-path=") }.substringAfter('=')).writeText(report(head))
        return ExportOutput(0, "", "")
    }

    private fun shell(report: (String) -> String = { "[]" }): (ExportCommand) -> ExportOutput = { command ->
        when (command.arguments.first()) {
            "java" -> copybara(command)
            "gitleaks" -> gitleaks(command, report)
            else -> execute(command)
        }
    }

    private val binaries = ExportBinaries(java = "java", copybara = "copybara_deploy.jar", gitleaks = "gitleaks")

    private fun request(declaration: ExportDeclaration, root: File, run: String, squash: Boolean = false) =
        ExportKernel.PlanRequest(declaration, root, binaries, run, "fixture-host", squash)

    private fun exported(fixture: Fixture, declaration: ExportDeclaration, run: String) {
        val digest = ExportKernel.store(fixture.root, ExportKernel.plan(request(declaration, fixture.root, "plan-$run"), shell()))
        ExportKernel.apply(ExportKernel.ApplyRequest(declaration, fixture.root, digest, "apply-$run", "fixture-host"), shell())
    }

    private fun published(fixture: Fixture): ExportDeclaration {
        write(fixture.root, "reaktor/settings.gradle.kts", "include(\":core\")\ninclude(\":board\")\nincludeBuild(\"dependeasy\")\n")
        git(fixture.root, "commit", "-m", "the export builds on its own", "--", "reaktor/settings.gradle.kts")
        val declaration = declaration(fixture, listOf(ExportAllowance("core/src/Main.kt", "marker:home-path", ExportKernel.hash("val home = \"$home\""))))
        exported(fixture, declaration, "0001")
        return declaration
    }

    private fun revise(public: File, number: Int, change: (File) -> Unit): String {
        val clone = directory.resolve("pull-$number")
        change(clone)
        git(clone, "push", "--quiet", "--force", public.absolutePath, "HEAD:refs/pull/$number/head")
        return git(clone, "rev-parse", "HEAD")
    }

    private fun contribution(public: File, number: Int, base: String? = null, change: (File) -> Unit): String {
        git(directory, "clone", "--quiet", public.absolutePath, directory.resolve("pull-$number").absolutePath)
        base?.let { git(directory.resolve("pull-$number"), "checkout", "--quiet", "-B", "work", it) }
        return revise(public, number, change)
    }

    private fun commit(at: File, author: String, message: String, vararg paths: String) {
        git(at, "add", *paths)
        git(at, "commit", "--quiet", "-m", message, environment = mapOf("GIT_AUTHOR_NAME" to author, "GIT_AUTHOR_EMAIL" to "${author.lowercase()}@example.com"))
    }

    private var imports = 0

    private fun importing(root: File, declaration: ExportDeclaration, number: Int, report: (String) -> String = { "[]" }) =
        ExportKernel.importPullRequest(ExportKernel.ImportRequest(declaration, root, number, binaries, "import-${++imports}-of-$number", "fixture-host"), shell(report))

    private fun refusal(root: File, declaration: ExportDeclaration, number: Int, report: (String) -> String = { "[]" }) =
        assertFailsWith<IllegalArgumentException> { importing(root, declaration, number, report) }.message

    @Test fun `the export plan covers the placed tree, restores gitlinks and refuses findings until they are allowed`() {
        val fixture = fixture()
        val leak = { head: String -> """[{"RuleID":"generic-api-key","File":"core/src/Main.kt","StartLine":2,"Commit":"$head","Secret":"REDACTED"}]""" }
        val refused = ExportKernel.plan(request(declaration(fixture), fixture.root, "plan-0001"), shell(leak))
        assertEquals(listOf(ExportLeftOut(".claude", "excluded"), ExportLeftOut("plans", "excluded"), ExportLeftOut("secret", "private module")), refused.leftOut)
        assertEquals(mapOf("core/external/lib" to fixture.seed), refused.gitlinks)
        assertEquals(listOf("docs"), refused.removedFromPublic)
        assertEquals(listOf("Export", "Submodules follow the source repository"), refused.commits.map { it.subject })
        assertEquals(fixture.seed, refused.publicHead)
        assertEquals(null, refused.lastExported)
        assertTrue(refused.squashed)
        val scratch = ExportKernel.workspace(fixture.root, "reaktor").resolve("scratch.git")
        assertEquals("160000 commit ${fixture.seed}\tcore/external/lib", git(scratch, "ls-tree", refused.head, "core/external/lib"))
        assertEquals(refused.head, git(scratch, "rev-parse", "refs/dependeasy/plans/plan-0001"))
        val line = "val home = \"$home\""
        assertEquals(setOf(ExportFinding("core/src/Main.kt", 2, "marker:home-path", ExportKernel.hash(line), refused.commits[0].sha),
            ExportFinding("core/src/Main.kt", 2, "gitleaks:generic-api-key", ExportKernel.hash(line), refused.head)), refused.findings.toSet())
        assertContains(refused.refusals, "settings.gradle.kts includes :secret, which did not go out")
        assertEquals(3, refused.refusals.size)
        assertFalse(refused.refusals.any { line in it || home in it })

        val configuration = ExportKernel.workspace(fixture.root, "reaktor").resolve("export/copy.bara.sky").readText()
        listOf("\"reaktor/core/**\"", "\"reaktor/plane-views/board/**\"", "\"reaktor/README.md\"", "\"dependeasy/**\"", "\"reaktor/**/.claude/**\"",
            "\"reaktor/.claude/**\"", "\"reaktor/plans/**\"", "\"dependeasy/**/.claude/**\"", "destination_files = glob([\"**\"], exclude = [\"core/external/lib\"])",
            "authoring.pass_thru(\"Owner <owner@example.com>\")", "core.move(\"reaktor\", \"\")", "metadata.replace_message(",
            "Co-Authored-By: Helper <helper@example.com>", "replacement = \"[private]\"").forEach { assertContains(configuration, it) }
        assertFalse("secret" in configuration)
        assertEquals(1, Regex("Co-Authored-By: Helper").findAll(configuration).count())
        assertEquals(3, Regex("metadata.scrubber").findAll(configuration).count())
        val first = copybaraRuns.single()
        assertEquals(listOf("--last-rev", fixture.seed, "--force", "--squash"), first.takeLast(4))

        write(fixture.root, "reaktor/settings.gradle.kts", "include(\":core\")\ninclude(\":board\")\nincludeBuild(\"dependeasy\")\n")
        git(fixture.root, "commit", "-m", "the export builds on its own", "--", "reaktor/settings.gradle.kts")
        val allowances = listOf(ExportAllowance("core/src/Main.kt", "marker:home-path", ExportKernel.hash(line)),
            ExportAllowance("core/src/Main.kt", "gitleaks:generic-api-key", ExportKernel.hash(line)))
        val declaration = declaration(fixture, allowances)
        val plan = ExportKernel.plan(request(declaration, fixture.root, "plan-0002"), shell(leak))
        assertEquals(emptyList(), plan.refusals)
        assertEquals(2, plan.allowed.size)
        val digest = ExportKernel.store(fixture.root, plan)
        assertEquals(plan, ExportKernel.retained(fixture.root, "reaktor", digest))

        assertEquals("Export declaration changed after planning", assertFailsWith<IllegalArgumentException> {
            ExportKernel.apply(ExportKernel.ApplyRequest(declaration(fixture), fixture.root, digest, "apply-0000", "fixture-host"), shell())
        }.message)
        val receipt = ExportKernel.apply(ExportKernel.ApplyRequest(declaration, fixture.root, digest, "apply-0001", "fixture-host"), shell())
        assertEquals(ReceiptStatus.Succeeded, receipt.result)
        assertEquals(plan.head, git(fixture.public, "rev-parse", "refs/heads/main"))
        assertEquals(fixture.seed, receipt.publicBefore)
        assertEquals(listOf(receipt), ExportKernel.receipts(fixture.root, "reaktor"))
        assertContains(assertFailsWith<IllegalArgumentException> {
            ExportKernel.apply(ExportKernel.ApplyRequest(declaration, fixture.root, digest, "apply-0002", "fixture-host"), shell())
        }.message.orEmpty(), "Public main moved since planning")

        val quiet = ExportKernel.plan(request(declaration, fixture.root, "plan-0003"), shell())
        assertEquals(emptyList(), quiet.commits)
        assertEquals(plan.head, quiet.head)
        assertEquals(git(fixture.root, "rev-parse", "HEAD"), quiet.lastExported)
        assertFalse(quiet.squashed)

        val tampered = ExportKernel.planFile(fixture.root, "reaktor", digest)
        tampered.writeText(tampered.readText().replace("fixture-host", "other-host"))
        assertContains(assertFailsWith<IllegalArgumentException> { ExportKernel.retained(fixture.root, "reaktor", digest) }.message.orEmpty(), "does not match")
    }

    @Test fun `an outside pull request becomes one import commit on the revision its base was exported from`() {
        val fixture = fixture()
        val declaration = published(fixture)
        val exported = git(fixture.root, "rev-parse", "HEAD")
        val status = git(fixture.root, "status", "--porcelain")
        val head = contribution(fixture.public, 1) { clone ->
            write(clone, "README.md", "Reaktor, improved\n")
            write(clone, "core/NEW.md", "new\n")
            write(clone, "dependeasy/NOTE.md", "note\n")
            clone.resolve("core/logo.bin").writeBytes(ByteArray(256) { it.toByte() })
            Files.createSymbolicLink(clone.resolve("core/current").toPath(), Paths.get("src/Main.kt"))
            commit(clone, "Contributor", "Improve the readme", "README.md", "core/NEW.md", "dependeasy/NOTE.md", "core/logo.bin", "core/current")
            write(clone, "core/NEW.md", "new, reviewed\n")
            commit(clone, "Friend", "Add a note\n\nCo-Authored-By: Reviewer <reviewer@example.com>", "core/NEW.md")
        }
        val receipt = importing(fixture.root, declaration, 1)
        val branch = "import/reaktor/pr-1"
        val imported = git(fixture.root, "rev-parse", branch)
        assertEquals(ExportReceipt(receipt.run, "reaktor", "import", null, imported, head, null, ReceiptStatus.Succeeded,
            "Pull request 1 is $branch, one commit on $exported. Placement is not checked: before it merges, a lane runs verifyPlacement and the " +
                "affected products' builds on $branch", "fixture-host", receipt.startedAtEpochMillis, receipt.finishedAtEpochMillis), receipt)
        assertContains(ExportKernel.receipts(fixture.root, "reaktor"), receipt)
        assertEquals(exported, git(fixture.root, "rev-parse", "$branch^"))
        assertEquals(listOf("A\tdependeasy/NOTE.md", "M\treaktor/README.md", "A\treaktor/core/NEW.md", "A\treaktor/core/current", "A\treaktor/core/logo.bin"),
            git(fixture.root, "diff", "--name-status", "$branch^", branch).lines())
        assertEquals(git(fixture.public, "rev-parse", "$head:core/logo.bin"), git(fixture.root, "rev-parse", "$branch:reaktor/core/logo.bin"))
        assertEquals("120000", git(fixture.root, "ls-tree", branch, "reaktor/core/current").substringBefore(' '))
        assertEquals("new, reviewed", git(fixture.root, "show", "$branch:reaktor/core/NEW.md"))
        assertEquals("Friend <friend@example.com> | Owner <owner@example.com> | ${git(fixture.public, "log", "-1", "--format=%aI", head)}",
            git(fixture.root, "log", "-1", "--format=%an <%ae> | %cn <%ce> | %aI", branch))
        assertEquals("Add a note\n\nCo-Authored-By: Reviewer <reviewer@example.com>\nCo-Authored-By: Contributor <contributor@example.com>\n" +
            "Imported-From: ${fixture.public.absolutePath} pull request 1 at $head", git(fixture.root, "log", "-1", "--format=%B", branch))
        assertEquals(status, git(fixture.root, "status", "--porcelain"))
        assertEquals(exported, git(fixture.root, "rev-parse", "HEAD"))
        assertEquals(listOf("refs/heads/$branch", "refs/heads/main"), git(fixture.root, "for-each-ref", "--format=%(refname)").lines())

        assertEquals("Pull request 1 at $head is already $branch", importing(fixture.root, declaration, 1).message)
        assertEquals(imported, git(fixture.root, "rev-parse", branch))
        val newer = revise(fixture.public, 1) { clone ->
            write(clone, "README.md", "Reaktor, improved again\n")
            commit(clone, "Contributor", "Polish the readme", "README.md")
        }
        importing(fixture.root, declaration, 1)
        val again = git(fixture.root, "rev-parse", branch)
        assertNotEquals(imported, again)
        assertEquals(exported, git(fixture.root, "rev-parse", "$branch^"))
        assertEquals("Reaktor, improved again", git(fixture.root, "show", "$branch:reaktor/README.md"))
        assertContains(git(fixture.root, "log", "-1", "--format=%B", branch), "pull request 1 at $newer")
        git(fixture.root, "update-ref", "refs/heads/$branch", git(fixture.root, "commit-tree", "$branch^{tree}", "-p", branch, "-m", "the owner's fix"), again)
        assertEquals("$branch holds commits that no import of pull request 1 wrote: move them to another branch first", refusal(fixture.root, declaration, 1))
    }

    @Test fun `pull requests on an older export or with public main merged in start from their own base`() {
        val fixture = fixture()
        val declaration = published(fixture)
        val first = git(fixture.root, "rev-parse", "HEAD")
        val older = git(fixture.public, "rev-parse", "main")
        write(fixture.root, "reaktor/core/src/Second.kt", "package core\n")
        git(fixture.root, "add", "reaktor/core/src/Second.kt")
        git(fixture.root, "commit", "-m", "a second export", "--", "reaktor/core/src/Second.kt")
        exported(fixture, declaration, "0002")
        val second = git(fixture.root, "rev-parse", "HEAD")
        contribution(fixture.public, 2, older) { clone ->
            write(clone, "core/OLDER.md", "older\n")
            commit(clone, "Contributor", "Start from the first export", "core/OLDER.md")
        }
        contribution(fixture.public, 3, older) { clone ->
            write(clone, "core/MERGED.md", "merged\n")
            commit(clone, "Contributor", "Start early", "core/MERGED.md")
            git(clone, "merge", "--quiet", "--no-edit", "origin/main")
        }
        importing(fixture.root, declaration, 2)
        importing(fixture.root, declaration, 3)
        assertEquals(first, git(fixture.root, "rev-parse", "import/reaktor/pr-2^"))
        assertEquals("A\treaktor/core/OLDER.md", git(fixture.root, "diff", "--name-status", "import/reaktor/pr-2^", "import/reaktor/pr-2"))
        assertEquals(second, git(fixture.root, "rev-parse", "import/reaktor/pr-3^"))
        assertEquals("A\treaktor/core/MERGED.md", git(fixture.root, "diff", "--name-status", "import/reaktor/pr-3^", "import/reaktor/pr-3"))
    }

    @Test fun `the import refuses what the export does not carry back and what the next export would refuse`() {
        val fixture = fixture()
        val declaration = published(fixture)
        val exported = git(fixture.root, "rev-parse", "HEAD")
        contribution(fixture.public, 2) { clone ->
            write(clone, "plans/new.md", "plan\n")
            write(clone, "secret/Leak.kt", "leak\n")
            write(clone, "dependeasy/.claude/notes.md", "notes\n")
            clone.resolve(".gitmodules").appendText("\tbranch = main\n")
            git(clone, "update-index", "--cacheinfo", "160000,$exported,core/external/lib")
            git(clone, "mv", "core/src/Main.kt", "plans/Main.kt")
            Files.createSymbolicLink(clone.resolve("core/escape").toPath(), Paths.get("../secret/Leak.kt"))
            Files.createSymbolicLink(clone.resolve("dependeasy/up").toPath(), Paths.get("../core/src"))
            commit(clone, "Contributor", "Reach past the export", "plans/new.md", "secret/Leak.kt", "dependeasy/.claude/notes.md", ".gitmodules",
                "core/escape", "dependeasy/up")
        }
        assertEquals("Pull request 2 changes what the export does not carry back: .gitmodules (submodules), core/escape (symlink leaving the export), " +
            "core/external/lib (gitlink), dependeasy/.claude/notes.md (excluded), dependeasy/up (symlink leaving the export), plans/Main.kt (excluded), " +
            "plans/new.md (excluded), secret/Leak.kt (private module)", refusal(fixture.root, declaration, 2))
        contribution(fixture.public, 3) { clone ->
            write(clone, "README.md", "Reaktor, again\n")
            commit(clone, "Contributor", "Claim an export\n\n${ExportProtocol.OriginLabel}: $exported", "README.md")
        }
        assertEquals("Pull request 3's message carries a ${ExportProtocol.OriginLabel} label, which only exports write", refusal(fixture.root, declaration, 3))
        val line = "val home = \"$home\""
        contribution(fixture.public, 4) { clone ->
            write(clone, "core/src/Home.kt", "$line\n")
            write(clone, "settings.gradle.kts", "include(\":core\")\ninclude(\":board\")\ninclude(\":secret\")\nincludeBuild(\"dependeasy\")\n")
            commit(clone, "Contributor", "Bring a home along", "core/src/Home.kt", "settings.gradle.kts")
        }
        val leak = { head: String -> """[{"RuleID":"generic-api-key","File":"core/src/Home.kt","StartLine":1,"Commit":"$head","Secret":"REDACTED"}]""" }
        val hash = ExportKernel.hash(line).take(16)
        assertEquals("The next export of reaktor would refuse pull request 4:\nsettings.gradle.kts includes :secret, which did not go out\n" +
            "core/src/Home.kt:1 marker:home-path, line hash $hash\ncore/src/Home.kt:1 gitleaks:generic-api-key, line hash $hash",
            refusal(fixture.root, declaration, 4, leak))
        contribution(fixture.public, 5) { clone ->
            write(clone, "plane-views/newmodule/build.gradle.kts", "")
            commit(clone, "Contributor", "Start a module", "plane-views/newmodule/build.gradle.kts")
        }
        assertEquals("Pull request 5 adds reaktor/plane-views/newmodule, which no plane places: place it in the root first", refusal(fixture.root, declaration, 5))

        val main = git(fixture.public, "rev-parse", "main")
        val index = mapOf("GIT_INDEX_FILE" to directory.resolve("hand.index").absolutePath)
        git(fixture.public, "read-tree", main, environment = index)
        git(fixture.public, "update-index", "--cacheinfo", "100644,${git(fixture.public, "hash-object", "-w", "--stdin", input = "Reaktor, by hand\n")},README.md",
            environment = index)
        val tree = git(fixture.public, "write-tree", environment = index)
        git(fixture.public, "update-ref", "refs/heads/main", git(fixture.public, "commit-tree", tree, "-p", main, "-m", "By hand\n\n${ExportProtocol.OriginLabel}: $exported"))
        contribution(fixture.public, 6) { clone ->
            write(clone, "README.md", "Reaktor, edited\n")
            commit(clone, "Contributor", "Edit the readme", "README.md")
        }
        assertEquals("Pull request 6's base differs from $exported at README.md", refusal(fixture.root, declaration, 6))
        val unlabelled = git(fixture.public, "commit-tree", tree, "-p", main, "-m", "By hand")
        git(fixture.public, "update-ref", "refs/heads/main", unlabelled)
        contribution(fixture.public, 7) { clone ->
            write(clone, "README.md", "Reaktor, edited\n")
            commit(clone, "Contributor", "Edit the readme", "README.md")
        }
        assertEquals("Pull request 7 starts from $unlabelled, which carries no ${ExportProtocol.OriginLabel} label: only a commit an export wrote can be its base",
            refusal(fixture.root, declaration, 7))
        assertEquals("refs/heads/main", git(fixture.root, "for-each-ref", "--format=%(refname)"))
    }

    @Test fun `an unplaced folder and drifting submodules refuse the plan before Copybara runs`() {
        val fixture = fixture()
        write(fixture.root, "reaktor/tools/run.sh", "echo\n")
        write(fixture.root, ".gitmodules", "[submodule \"reaktor/core/external/lib\"]\n\tpath = reaktor/core/external/lib\n\turl = https://example.com/fork.git\n")
        git(fixture.root, "add", "-A")
        git(fixture.root, "commit", "-m", "a new folder")
        val message = assertFailsWith<IllegalArgumentException> {
            ExportKernel.plan(request(declaration(fixture), fixture.root, "plan-0004"), shell())
        }.message.orEmpty()
        assertContains(message, "reaktor/tools is not placed")
        assertContains(message, "the root .gitmodules lists reaktor/core/external/lib (https://example.com/fork.git)")
        assertEquals(emptyList(), copybaraRuns)
    }

    @Test fun `placement reads the plane table and every top-level entry must be placed`() {
        val table = PlaneTable("fixture", "dev.fixture", listOf(
            Placement("open", Plane.Origin, Visibility.Public, Stage.Stable),
            Placement("closed", Plane.Data, Visibility.Private, Stage.Stable),
            Placement("leaving", null, Visibility.Public, Stage.Stable, leavesBy = dev.shibasis.dependeasy.planes.Move.ToolingSplit)))
        assertEquals(listOf(ExportModule("open", listOf("open", "plane-origin/open")), ExportModule("leaving", listOf("leaving"))),
            ExportKernel.modules(table, Visibility.Public))
        val declaration = ExportDeclaration("fixture", "unused", "src", "Owner <o@example.com>", placed = true,
            modules = ExportKernel.modules(table, Visibility.Public), privateModules = ExportKernel.modules(table, Visibility.Private),
            containers = ExportKernel.Containers, files = listOf("gradle/", "plane-origin/README.md"), excludes = listOf("**/.mcp.json", "reports/"))
        val classified = ExportKernel.classify(declaration, listOf(ExportKernel.SourceEntry("gradle", "tree"), ExportKernel.SourceEntry("plane-origin", "tree"),
            ExportKernel.SourceEntry("plane-data", "tree"), ExportKernel.SourceEntry("leaving", "tree"), ExportKernel.SourceEntry(".mcp.json", "blob"),
            ExportKernel.SourceEntry("reports", "tree"), ExportKernel.SourceEntry("notes.txt", "blob"))) { folder ->
            when (folder) {
                "plane-origin" -> listOf(ExportKernel.SourceEntry("plane-origin/open", "tree"), ExportKernel.SourceEntry("plane-origin/README.md", "blob"), ExportKernel.SourceEntry("plane-origin/stray", "tree"))
                "plane-data" -> listOf(ExportKernel.SourceEntry("plane-data/closed", "tree"))
                else -> emptyList()
            }
        }
        assertEquals(listOf("gradle", "leaving", "plane-origin/README.md", "plane-origin/open"), classified.included.map { it.path })
        assertEquals(listOf(ExportLeftOut(".mcp.json", "excluded"), ExportLeftOut("plane-data/closed", "private module"), ExportLeftOut("reports", "excluded")), classified.leftOut)
        assertEquals(listOf("notes.txt", "plane-origin/stray"), classified.unplaced)
        assertEquals(listOf("**/.mcp.json", ".mcp.json", ".mcp.json/**"), ExportKernel.exclusionGlobs("**/.mcp.json"))
        assertEquals(listOf("reports/**"), ExportKernel.exclusionGlobs("reports/"))
        assertTrue(ExportKernel.exported(declaration, classified.included, "plane-origin/open/src/A.kt"))
        assertFalse(ExportKernel.exported(declaration, classified.included, "plane-origin/open/.mcp.json"))
        assertFalse(ExportKernel.exported(declaration, classified.included, "plane-data/closed/A.kt"))
        val whole = declaration.copy(placed = false)
        assertEquals(emptyList(), ExportKernel.classify(whole, listOf(ExportKernel.SourceEntry("notes.txt", "blob"))) { emptyList() }.unplaced)
    }

    @Test fun `configured rewrites emit Copybara core replace transforms after source move`() {
        val base = ExportDeclaration(
            repository = "reaktor",
            url = "https://example.com/reaktor.git",
            source = "reaktor",
            author = "Owner <owner@example.com>",
            carries = listOf(ExportCarry("dependeasy", "dependeasy")),
        )
        val linkRewrite = ExportRewrite(
            before = "link:../dependeasy/javascript",
            after = "link:./dependeasy/javascript",
            paths = listOf("package.json", "pnpm-lock.yaml"),
        )
        val rewritten = base.copy(rewrites = listOf(linkRewrite))
        val included = listOf(
            ExportKernel.SourceEntry("package.json", "blob"),
            ExportKernel.SourceEntry("pnpm-lock.yaml", "blob"),
        )
        val config = ExportKernel.configuration(rewritten, "file:///origin.git", included, emptyList(), null)
        val move = "core.move(\"reaktor\", \"\")"
        val replace = "core.replace(before = \"link:../dependeasy/javascript\", " +
            "after = \"link:./dependeasy/javascript\", paths = glob([\"package.json\", \"pnpm-lock.yaml\"]))"
        assertContains(config, move)
        assertContains(config, replace)
        assertTrue(config.indexOf(move) < config.indexOf(replace))
        assertNotEquals(ExportKernel.declarationDigest(base), ExportKernel.declarationDigest(rewritten))
    }

    @Test fun `settings, submodules and scans read only what went out`() {
        val present = setOf("core/build.gradle.kts", "plane-views/board/build.gradle.kts", "dependeasy/settings.gradle.kts")
        assertEquals(listOf("settings.gradle.kts includes :gone, which did not go out", "settings.gradle.kts includes the build ../elsewhere, which did not go out"),
            ExportKernel.settingsProblems("include(\":core\", \":board\")\ninclude(\":gone\")\ninclude(\":\$dynamic\")\nincludeBuild(\"../elsewhere\")\n" +
                "includeBuild(listOf(\"../dependeasy\", \"dependeasy\").first { file(it).exists() })\n", { it in present }, ExportKernel.Containers))
        assertEquals(emptyList(), ExportKernel.submoduleDrift("reaktor",
            "[submodule \"reaktor/a\"]\n\tpath = reaktor/a\n\turl = u\n[submodule \"consumer/b\"]\n\tpath = consumer/b\n\turl = v\n",
            "[submodule \"a\"]\n  path = a\n  url = u\n"))
        assertEquals(listOf("reaktor/.gitmodules lists a, which is not a gitlink in the export"), ExportKernel.gitlinkProblems("reaktor", emptySet(), "[submodule \"a\"]\n\tpath = a\n\turl = u\n"))

        val patch = directory.resolve("scan.patch").apply {
            writeText("\u0000c1\n\ndiff --git a/x.kt b/x.kt\n--- a/x.kt\n+++ b/x.kt\n@@ -1,0 +4,3 @@\n+fine\n++++ $session\n+$home\n" +
                "\u0000c2\n\ndiff --git a/y.kt b/y.kt\n--- a/y.kt\n+++ /dev/null\n@@ -1 +0,0 @@\n-$thread\n")
        }
        assertEquals(listOf(ExportFinding("x.kt", 5, "marker:agent-session", ExportKernel.hash("+++ $session"), "c1"),
            ExportFinding("x.kt", 6, "marker:home-path", ExportKernel.hash(home), "c1")), ExportKernel.scanPatch(ExportKernel.DefaultMarkers, patch))
        val log = "c3\u0000Owner\u0000owner@example.com\u0000Owner\u0000owner@example.com\u0000Subject\n\nSee $thread\n\u0001\n"
        assertEquals(listOf(ExportFinding(ExportKernel.MessagePath, 3, "marker:agent-thread", ExportKernel.hash("See $thread"), "c3")),
            ExportKernel.scanMessages(ExportKernel.DefaultMarkers, log))
        val declaration = ExportDeclaration("r", "u", "s", "O <o@example.com>", allowances = listOf(ExportAllowance(ExportKernel.MessagePath, "marker:agent-thread", ExportKernel.hash("See $thread"))))
        assertEquals(1, ExportKernel.partition(declaration, ExportKernel.scanMessages(ExportKernel.DefaultMarkers, log)).second.size)
        assertEquals("regex:${ExportKernel.DefaultMarkers[0].pattern}==>[private]\n", ExportKernel.expressions(ExportKernel.DefaultMarkers.take(1)))
        listOf("src/main/kotlin/dev/shibasis/dependeasy/model/web/ExportKernel.kt", "src/test/kotlin/dev/shibasis/dependeasy/model/ExportKernelTest.kt").forEach { path ->
            val source = File(path)
            assertTrue(source.isFile, path)
            source.readLines().forEachIndexed { index, text ->
                assertFalse(ExportKernel.DefaultMarkers.any { Regex(it.pattern).containsMatchIn(text) }, "$path:${index + 1} trips its own markers")
            }
        }
    }

    @Test fun `the filter-repo cut keeps the folder's whole history under its old paths and scrubs messages`() {
        val filterRepo = sequenceOf(System.getenv("GIT_FILTER_REPO"), "/opt/homebrew/bin/git-filter-repo", "/usr/local/bin/git-filter-repo")
            .filterNotNull().firstOrNull { File(it).isFile }
        assumeTrue(filterRepo != null)
        val root = directory.resolve("root").apply { mkdirs() }
        git(root, "init", "-b", "main")
        write(root, "dependeasy/build.gradle.kts", "one\n")
        write(root, "dependeasy/notes.md", "see $home\n")
        write(root, "other/App.kt", "app\n")
        git(root, "add", "-A")
        git(root, "commit", "-m", "dependeasy begins, see $session")
        git(root, "mv", "dependeasy", "reaktor-dependeasy")
        git(root, "commit", "-m", "the move")
        write(root, "reaktor-dependeasy/build.gradle.kts", "two\n")
        git(root, "commit", "-am", "dependeasy changes")
        write(root, "other/App.kt", "app two\n")
        git(root, "commit", "-am", "an unrelated change")
        val declaration = ExportDeclaration("dependeasy", "unused", "reaktor-dependeasy", "Owner <o@example.com>",
            markers = ExportKernel.DefaultMarkers, cut = ExportCut(listOf("dependeasy")))
        val record = ExportKernel.cut(ExportKernel.CutRequest(declaration, root, ExportBinaries(filterRepo = filterRepo)), ::execute)
        val cut = ExportKernel.workspace(root, "dependeasy").resolve("cut.git")
        assertEquals(git(root, "rev-parse", "HEAD"), record.lastRoot)
        assertEquals(2, record.commits)
        assertEquals(listOf("build.gradle.kts", "notes.md"), git(cut, "ls-tree", "--name-only", record.head).lines())
        assertEquals("two", git(cut, "show", "${record.head}:build.gradle.kts"))
        assertEquals("see [private]project", git(cut, "show", "${record.head}:notes.md"))
        assertEquals("dependeasy begins, see [private]", git(cut, "log", "--reverse", "--format=%s", record.head).lines().first())
        assertEquals(record.lastRoot, git(cut, "log", "-1", "--format=%(trailers:key=${ExportProtocol.OriginLabel},valueonly)", record.head))
        assertContains(assertFailsWith<IllegalArgumentException> {
            ExportKernel.cut(ExportKernel.CutRequest(declaration, root, ExportBinaries(filterRepo = filterRepo)), ::execute)
        }.message.orEmpty(), "it is made once")

        val public = directory.resolve("public-dependeasy.git")
        git(directory, "init", "--bare", "-b", "main", public.absolutePath)
        git(cut, "push", "--quiet", public.absolutePath, "${record.head}:refs/heads/main")
        val published = declaration.copy(url = public.absolutePath)
        contribution(public, 1) { clone ->
            write(clone, "build.gradle.kts", "three\n")
            commit(clone, "Contributor", "An outside change", "build.gradle.kts")
        }
        importing(root, published, 1)
        assertEquals(record.lastRoot, git(root, "rev-parse", "import/dependeasy/pr-1^"))
        assertEquals("M\treaktor-dependeasy/build.gradle.kts", git(root, "diff", "--name-status", "import/dependeasy/pr-1^", "import/dependeasy/pr-1"))
        contribution(public, 2) { clone ->
            write(clone, "notes.md", "see the docs\n")
            commit(clone, "Contributor", "Point at the docs", "notes.md")
        }
        assertEquals("Pull request 2's base differs from ${record.lastRoot} at notes.md", refusal(root, published, 2))
    }
}
