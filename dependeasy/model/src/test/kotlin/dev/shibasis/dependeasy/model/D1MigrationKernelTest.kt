package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.migrations.D1MigrationKernel
import dev.shibasis.dependeasy.model.migrations.DatabaseMigrations
import dev.shibasis.dependeasy.model.migrations.MigrationSpec
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class D1MigrationKernelTest {
    @TempDir lateinit var temporary: File

    private fun fixture(owned: Boolean = true): Pair<File, MigrationSpec> {
        val repository = temporary.canonicalFile
        repository.resolve(".git").mkdir()
        repository.resolve(ExternalFolders.PolicyFile).writeText(
            """{"privateBuilds":["product"],"locations":{"product":{"worker/docs":${if (owned) "[\"services/docs\"]" else "[]"}}}}"""
        )
        val product = repository.resolve("product").apply { mkdir() }
        val worker = repository.resolve("services/docs").apply { mkdirs() }
        worker.resolve("migrations").mkdir()
        worker.resolve("migrations/0001_init.sql").writeText("CREATE TABLE item (id INTEGER);")
        worker.resolve("wrangler.dependeasy-prod.json").writeText(
            """{"d1_databases":[{"binding":"DOCS_DB","database_id":"fixture"}]}"""
        )
        val node = NodeId("product", ":workers", "docsMigrations")
        val environment = Environment("prod")
        val command = ProcessExecution("../services/docs", "wrangler", emptyList(), emptyList(),
            ToolRef("pnpm", "fixture"), emptyList(), emptyList())
        val deploy = WorkerDeploySpec(node, environment, ServiceRef("fixture"), command, "wrangler.dependeasy-prod.json")
        return product to MigrationSpec(node, environment,
            DatabaseMigrations.D1("@repo/services/docs/migrations", deploy, "DOCS_DB", listOf(environment)))
    }

    @Test fun plansD1MigrationsInADeclaredSibling() {
        val (root, spec) = fixture()
        val plan = D1MigrationKernel.plan(spec, root, "git-sha", "runner") { request ->
            assertEquals(listOf("d1", "execute", "DOCS_DB"), request.arguments.take(3))
            """[{"success":true,"results":[]}]"""
        }
        assertEquals("@repo/services/docs/migrations/0001_init.sql", plan.files.single().path)
        assertEquals(listOf("0001"), plan.pending)
    }

    @Test fun refusesD1MigrationsInAnUnownedSibling() {
        val (root, spec) = fixture(owned = false)
        assertFailsWith<IllegalStateException> {
            D1MigrationKernel.plan(spec, root, "git-sha", "runner") { throw AssertionError("Unexpected command") }
        }
    }

    @Test fun refusesASymbolicLinkForTheGeneratedConfiguration() {
        val (root, spec) = fixture()
        val config = temporary.resolve("services/docs/wrangler.dependeasy-prod.json")
        val alternate = config.resolveSibling("alternate.json")
        Files.move(config.toPath(), alternate.toPath())
        Files.createSymbolicLink(config.toPath(), alternate.toPath())
        assertFailsWith<IllegalStateException> {
            D1MigrationKernel.plan(spec, root, "git-sha", "runner") { throw AssertionError("Unexpected command") }
        }
    }
}
