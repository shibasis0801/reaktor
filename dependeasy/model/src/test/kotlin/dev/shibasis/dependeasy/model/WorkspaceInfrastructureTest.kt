package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.migrations.ClickHouse
import dev.shibasis.dependeasy.model.migrations.DatabaseMigrations
import dev.shibasis.dependeasy.model.migrations.MigrationKernel
import dev.shibasis.dependeasy.model.migrations.MigrationSpec
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WorkspaceInfrastructureTest {
    @Test fun selectsLegacyAndCurrentDirectories() = checkout { repository, build ->
        val legacy = build.resolve("cloud/k3s").apply { mkdirs() }
        assertEquals(legacy, WorkspaceInfrastructure.kubernetes(build, override = null))
        val current = repository.resolve("infra/k3s").apply { mkdirs() }
        assertEquals(current, WorkspaceInfrastructure.kubernetes(build, override = null))
        legacy.delete()
        assertEquals(current, WorkspaceInfrastructure.kubernetes(build, override = null))
        assertEquals("@repo/infra/k3s", ExternalFolders(build).identity(current, "Infrastructure"))
    }

    @Test fun overrideWinsWithinTheOwnedWorkspace() = checkout { repository, build ->
        repository.resolve("infra/k3s").mkdirs()
        val override = build.resolve("operator-cluster").apply { mkdir() }
        assertEquals(override, WorkspaceInfrastructure.kubernetes(build, "operator-cluster"))
        listOf("missing", "../unowned", "../infra/*").forEach {
            assertFailsWith<IllegalArgumentException> { WorkspaceInfrastructure.kubernetes(build, it) }
        }
    }

    @Test fun refusesAnExternalSymlink() = checkout { repository, build ->
        val target = repository.resolve("different-cluster").apply { mkdir() }
        val infra = repository.resolve("infra").apply { mkdir() }
        Files.createSymbolicLink(infra.resolve("k3s").toPath(), target.toPath())
        assertFailsWith<IllegalArgumentException> { WorkspaceInfrastructure.kubernetes(build, override = null) }
        Files.delete(infra.resolve("k3s").toPath())
    }

    @Test fun aGeneratedWorkerConfigurationDoesNotSelectAnIncompleteLayout() = checkout { repository, build ->
        val legacy = build.resolve("targets/collector").apply { mkdirs() }
        legacy.resolve("wrangler.json").writeText("{}")
        val current = repository.resolve("infra/collector").apply { mkdirs() }
        current.resolve("wrangler.dependeasy-prod.json").writeText("{}")
        assertEquals(legacy, WorkspaceInfrastructure.worker(build, "collector", "targets/collector"))
        assertEquals(listOf(legacy), WorkspaceInfrastructure.workers(build))
        current.resolve("wrangler.json").writeText("{}")
        assertEquals(current, WorkspaceInfrastructure.worker(build, "collector", "targets/collector"))
        assertEquals(listOf(current), WorkspaceInfrastructure.workers(build))
    }

    @Test fun serviceLocationsRequireMarkersAndRecordEveryChoice() = checkout { repository, build ->
        val old = repository.resolve("host/endpoint").apply { mkdirs() }
        val current = repository.resolve("services/endpoint").apply { mkdirs() }
        val oldMarker = old.resolve("build.gradle.kts")
        val currentMarker = current.resolve("build.gradle.kts")
        assertEquals(null, WorkspaceInfrastructure.project(build, "endpoint"))
        oldMarker.writeText("")
        assertEquals(old, WorkspaceInfrastructure.project(build, "endpoint"))
        currentMarker.writeText("")
        val recorded = mutableSetOf<File>()
        assertEquals(current, WorkspaceInfrastructure.project(build, "endpoint") { it.also(recorded::add) })
        assertTrue(recorded.containsAll(listOf(old, current, oldMarker, currentMarker)))
        assertTrue(oldMarker.delete())
        assertEquals(current, WorkspaceInfrastructure.project(build, "endpoint"))
        Files.createSymbolicLink(oldMarker.toPath(), currentMarker.toPath())
        assertFailsWith<IllegalArgumentException> { WorkspaceInfrastructure.project(build, "endpoint") }
    }

    @Test fun clickHouseMigrationsFollowTheSelectedLayout() = checkout { repository, build ->
        val legacy = build.resolve("cloud/k3s/clickhouse").apply { mkdirs() }
        val current = repository.resolve("infra/k3s/clickhouse")
        val override = build.resolve("operator-cluster/clickhouse").apply { mkdirs() }
        val environment = Environment("test")
        fun spec(directory: String) = MigrationSpec(NodeId("app", ":", "clickhouse"), environment,
            DatabaseMigrations.ClickHouse(directory, listOf("schema.sql"), mapOf(environment to "app"), "app", "app-0", ServiceRef("clickhouse")),
            "kubeconfig")
        legacy.resolve("schema.sql").writeText("CREATE TABLE example (id UInt64)")
        val legacySpec = spec("cloud/k3s/clickhouse")
        assertEquals(legacy, WorkspaceInfrastructure.clickHouseMigrations(build, legacySpec.database.directory, null))
        assertEquals("cloud/k3s/clickhouse/schema.sql", MigrationKernel.files(legacySpec, build).single().path)
        assertTrue(legacy.renameTo(current.apply { parentFile.mkdirs() }))
        assertEquals(current, WorkspaceInfrastructure.clickHouseMigrations(build, legacySpec.database.directory, null))
        assertEquals(override, WorkspaceInfrastructure.clickHouseMigrations(build, legacySpec.database.directory, "operator-cluster"))
        val config = current.parentFile.resolve("kubeconfig").apply { createNewFile() }
        assertEquals(config, WorkspaceInfrastructure.clickHouseKubeconfig(build, "cloud/k3s/kubeconfig"))
        val explicit = build.resolve("configured/kubeconfig").apply { parentFile.mkdirs(); createNewFile() }
        assertEquals(explicit, WorkspaceInfrastructure.clickHouseKubeconfig(build, explicit.path))
        val expected = "@repo/infra/k3s/clickhouse"
        assertEquals("$expected/schema.sql", MigrationKernel.files(legacySpec, build).single().path)
        assertEquals("$expected/schema.sql", MigrationKernel.files(spec(expected), build).single().path)
        assertFailsWith<IllegalArgumentException> { MigrationKernel.files(spec("@repo/infra/unowned"), build) }
    }

    @Test fun compositeInfraBuildOwnsKubernetesWithReadOnlySourceAccess() {
        val repository = Files.createTempDirectory("workspace-infra-composite").toFile().canonicalFile
        try {
            repository.resolve(".git").mkdir()
            repository.resolve("settings.gradle.kts").writeText("rootProject.name = \"root\"\n")
            val app = repository.resolve("app").apply { mkdir() }
            app.resolve("settings.gradle.kts").writeText("rootProject.name = \"app\"\n")
            val infra = repository.resolve("infra").apply { mkdir() }
            infra.resolve("settings.gradle.kts").writeText("rootProject.name = \"infra\"\n")
            val k3s = infra.resolve("k3s").apply { mkdirs() }
            val ch = k3s.resolve("clickhouse").apply { mkdirs() }
            ch.resolve("schema.sql").writeText("CREATE TABLE example (id UInt64)")
            repository.resolve(ExternalFolders.PolicyFile).writeText("""{
                "privateBuilds":["app","infra"],
                "projectRoots":["app","infra"],
                "compositeBuilds":["app","infra"],
                "locations":{
                    "infra":{"kubernetes":["infra/k3s"]},
                    "app":{"kubernetes":["app/cloud/k3s"]}
                },
                "readOnlySources":{"app":["infra/k3s"]}
            }""")
            assertEquals(k3s, WorkspaceInfrastructure.kubernetes(app, override = null))
            val id = ExternalFolders(app).identitySource(ch, "ClickHouse migrations")
            assertEquals("@repo/infra/k3s/clickhouse", id)
            val spec = MigrationSpec(NodeId("app", ":", "clickhouse"), Environment("test"),
                DatabaseMigrations.ClickHouse(id, listOf("schema.sql"), mapOf(Environment("test") to "app"), "app", "app-0", ServiceRef("clickhouse")),
                "kubeconfig")
            assertEquals("@repo/infra/k3s/clickhouse/schema.sql", MigrationKernel.files(spec, app).single().path)
            assertFailsWith<IllegalArgumentException> { ExternalFolders(app).output("@repo/infra/k3s/clickhouse/out.sql") }
        } finally {
            repository.deleteRecursively()
        }
    }

    private fun checkout(test: (File, File) -> Unit) {
        val repository = Files.createTempDirectory("workspace-infrastructure").toFile().canonicalFile
        try {
            repository.resolve(".git").mkdir()
            repository.resolve(ExternalFolders.PolicyFile).writeText("""{
                "privateBuilds":["app"],"locations":{"app":{
                    "kubernetes":["infra/k3s","app/cloud/k3s"],
                    "project/endpoint":["services/endpoint","host/endpoint"],
                    "worker/collector":["infra/collector","app/targets/collector"]
                }}
            }""")
            test(repository, repository.resolve("app").apply { mkdir() })
        } finally {
            repository.deleteRecursively()
        }
    }
}
