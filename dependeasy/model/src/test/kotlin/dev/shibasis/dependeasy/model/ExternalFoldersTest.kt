package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.jvm.JvmEntry
import dev.shibasis.dependeasy.model.workers.WorkerSecretsKernel
import dev.shibasis.reaktor.core.build.Entry
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

object ExternalProgram {
    @Entry @JvmStatic fun main(args: Array<String>) = Unit
}

class ExternalFoldersTest {
    @TempDir lateinit var temporary: File

    private fun exercise(case: String) {
        val repo = temporary.resolve(case).resolve("repo").apply { mkdirs() }
        repo.resolve(".git").writeText("gitdir: fixture")
        val root = repo.resolve("app").apply { mkdir() }
        val outside = repo.parentFile.resolve("outside").apply { mkdir() }
        val peer = repo.resolve("peer").apply { mkdir() }
        peer.resolve("settings.gradle.kts").writeText("")
        val side = repo.resolve("components/feature").apply { mkdirs() }
        val target = when (case) {
            "outside" -> "../../outside"
            "symlink" -> {
                Files.createSymbolicLink(repo.resolve("escape").toPath(), outside.toPath())
                "../escape"
            }
            "build" -> "../peer/feature"
            "project" -> "../separate/feature"
            else -> "../components/feature"
        }
        root.resolve("settings.gradle.kts").writeText(if (case == "glob") "" else
            """includeWithPath("feature", "$target")""")
        if (case == "glob") root.resolve("pnpm-workspace.yaml").writeText("packages: ['../components/*']\n")
        if (case == "duplicate") peer.resolve("settings.gradle.kts").writeText(
            """includeWithPath("feature", "$target")""")
        val owners = when (case) {
            "public" -> "[]"
            "duplicate" -> """["app", "peer"]"""
            else -> """["app"]"""
        }
        repo.resolve(ExternalFolders.PolicyFile).writeText("""{"privateBuilds": $owners, "projectRoots": ["separate"]}""")
        val source = root.resolve("$target/src/ExternalFoldersTest.kt").normalize().apply {
            parentFile.mkdirs()
            writeText("package dev.shibasis.dependeasy.model\n")
        }
        val binary = root.resolve("ExternalProgram.class")
        binary.writeBytes(requireNotNull(ExternalProgram::class.java.getResourceAsStream("ExternalProgram.class")).use { it.readBytes() })
        fun entry() = JvmEntry.plan(listOf(binary), listOf(source), root, "app", FileSet(listOf(target)))
        fun route(location: String): Map<String, List<String>> {
            val node = Node(NodeId("app", ":feature", "assemble"), NodeKind.Target, "assemble", Effect.Build,
                HostRequirement(), null, null, Invocation.Gradle(listOf(":feature:assemble")),
                outputs = listOf(FileSet(listOf(location), OutputKind.JvmLibrary.name)))
            return BuildModelKernel.routing(
                BuildModel(producer = Producer(version = "fixture"), builds = listOf(BuildIdentity("app", ".")),
                    nodes = listOf(node)), "app", root).publicOutputs
        }
        if (case == "explicit") {
            assertEquals("@repo/components/feature/src/ExternalFoldersTest.kt", entry().source.file)
            assertEquals(source.canonicalFile, entry().source.resolve(root))
            val declared = route("$target/build/libs/app.jar")
            assertEquals(listOf("@repo/components/feature/build/libs/app.jar"), declared.getValue(":feature:assemble"))
            assertEquals(declared, route("../components/unused/../feature/build/libs/app.jar"))
            assertEquals(side.canonicalFile, ExternalFolders(root).projectDirectories().getValue("feature"))
            val alias = repo.parentFile.resolve("alias")
            Files.createSymbolicLink(alias.toPath(), repo.canonicalFile.toPath())
            val aliasSource = alias.resolve(repo.toPath().relativize(source.toPath()).toString())
            assertEquals(entry().source.file, ExternalFolders(alias.resolve("app")).identity(aliasSource, "Compiled source"))
            return
        }
        assertFailsWith<IllegalArgumentException>(case) { entry() }
        assertFailsWith<IllegalArgumentException>(case) { route("$target/build/libs/app.jar") }
    }

    @Test fun explicitFolder() = exercise("explicit")
    @Test fun externalGlob() = exercise("glob")
    @Test fun outsideRepository() = exercise("outside")
    @Test fun symlinkEscape() = exercise("symlink")
    @Test fun anotherBuild() = exercise("build")
    @Test fun anotherProject() = exercise("project")
    @Test fun publicBuild() = exercise("public")
    @Test fun competingOwners() = exercise("duplicate")

    @Test fun sharedWorkerSecretsUseOnlyTheExactOwnerGrant() {
        val repo = temporary.canonicalFile
        repo.resolve(".git").mkdir()
        val app = repo.resolve("app").apply { mkdir() }
        val owner = repo.resolve("owner").apply { mkdir() }
        val config = owner.resolve("config").apply { mkdir() }
        val allowed = config.resolve("allowed.env").apply { writeText("TEST_KEY=synthetic\n") }
        config.resolve("other.env").writeText("TEST_KEY=synthetic\n")
        repo.resolve(ExternalFolders.PolicyFile).writeText(
            """{"workerSecretSources":{"app":["owner/config/allowed.env"]}}""")
        val source = "@repo/owner/config/allowed.env"
        assertEquals(mapOf("TEST_KEY" to "synthetic"), WorkerSecretsKernel.values(listOf("TEST_KEY"), listOf(source), app))
        assertFailsWith<IllegalArgumentException> { ExternalFolders(app).workerSecretSource("@repo/owner/config/other.env") }
        assertFailsWith<IllegalArgumentException> { ExternalFolders(owner).workerSecretSource(source) }
        Files.delete(allowed.toPath())
        Files.createSymbolicLink(allowed.toPath(), config.resolve("other.env").toPath())
        assertFailsWith<IllegalArgumentException> { ExternalFolders(app).workerSecretSource(source) }
    }

    @Test fun commentsAndNegationsCannotClaimFolders() {
        val repo = temporary.canonicalFile
        repo.resolve(".git").mkdir()
        repo.resolve(ExternalFolders.PolicyFile).writeText("""{"privateBuilds":["app"]}""")
        val root = repo.resolve("app").apply { mkdir() }
        val yaml = root.resolve("pnpm-workspace.yaml")
        yaml.writeText("packages: ['!../feature']\n")
        root.resolve("settings.gradle.kts").writeText("""
            /*
            includeWithPath("feature", "../feature")
            */
        """.trimIndent())
        assertFailsWith<IllegalArgumentException> { ExternalFolders(root).workspacePattern("!../feature") }
        assertFailsWith<IllegalArgumentException> { ExternalFolders(root).resolve("../feature", "source") }
    }
}
