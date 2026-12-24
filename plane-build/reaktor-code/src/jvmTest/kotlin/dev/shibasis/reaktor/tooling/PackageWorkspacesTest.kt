package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PackageWorkspacesTest {
    private fun exercise(case: String) {
        val temporary = createTempDirectory().toFile()
        try {
            val repo = temporary.resolve("repo").apply { mkdir() }.canonicalFile
            repo.resolve(".git").mkdir()
            val root = repo.resolve("app").apply { mkdir() }
            val peer = repo.resolve("peer").apply { mkdir() }
            peer.resolve("settings.gradle.kts").writeText("")
            val outside = temporary.resolve("outside").apply { mkdir() }.canonicalFile
            repo.resolve("component/pkg").apply { mkdirs() }.resolve("package.json").writeText("""{"name":"external"}""")
            val location = when (case) {
                "glob" -> "../component/*"
                "negation" -> "!../component/pkg"
                "outside" -> "../../outside"
                "symlink" -> {
                    Files.createSymbolicLink(repo.resolve("escape").toPath(), outside.toPath())
                    "../escape"
                }
                "build" -> "../peer/pkg"
                "project" -> "../separate/pkg"
                else -> "../component/pkg"
            }
            if (case == "duplicate") peer.resolve("pnpm-workspace.yaml").writeText("packages: ['$location']\n")
            val owners = when (case) {
                "public" -> "[]"
                "duplicate" -> """["app", "peer"]"""
                else -> """["app"]"""
            }
            repo.resolve(ExternalFolders.PolicyFile).writeText("""{"privateBuilds":$owners,"projectRoots":["separate"]}""")
            val definition = root.resolve("pnpm-workspace.yaml").apply { writeText("packages: ['$location']\n") }
            if (case == "explicit") {
                assertEquals(listOf(location), PackageWorkspaces.paths(definition.parentFile))
            } else assertFailsWith<IllegalArgumentException>(case) { PackageWorkspaces.paths(definition.parentFile) }
        } finally {
            temporary.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun explicitFolder() = exercise("explicit")
    @Test fun externalGlob() = exercise("glob")
    @Test fun externalNegation() = exercise("negation")
    @Test fun outsideRepository() = exercise("outside")
    @Test fun symlinkEscape() = exercise("symlink")
    @Test fun anotherBuild() = exercise("build")
    @Test fun anotherProject() = exercise("project")
    @Test fun publicBuild() = exercise("public")
    @Test fun competingOwners() = exercise("duplicate")
}
