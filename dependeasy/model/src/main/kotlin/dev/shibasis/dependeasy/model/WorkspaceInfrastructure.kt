package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.migrations.ClickHouse
import java.io.File

object WorkspaceInfrastructure {
    private fun kubernetesChoices(root: File, record: (File) -> File = { it }): List<File> {
        val ownership = ExternalFolders(root)
        val canonical = root.canonicalFile
        val builds = (ownership.compositeDirectories().filter { it != canonical } + listOf(root)).distinct()
        return builds.flatMap { ExternalFolders(it).locationChoices("kubernetes", record) }.distinct()
    }

    fun kubernetes(root: File, override: String? = System.getenv("REAKTOR_K3S_ROOT"), record: (File) -> File = { it }): File {
        val ownership = ExternalFolders(root)
        if (!override.isNullOrBlank()) return ownership.location("kubernetes", "cloud/k3s", override, record = record)
        val canonical = root.canonicalFile
        val builds = (ownership.compositeDirectories().filter { it != canonical } + listOf(root)).distinct()
        return builds.firstNotNullOfOrNull { ExternalFolders(it).preferredLocation("kubernetes", null, record) }
            ?: ownership.location("kubernetes", "cloud/k3s", null, record = record)
    }

    fun clickHouseMigrations(root: File, declaration: String, override: String? = System.getenv("REAKTOR_K3S_ROOT")): File {
        val ownership = ExternalFolders(root)
        val directory = ownership.resolveSource(declaration, "ClickHouse migrations")
        val layout = kubernetesChoices(root).firstOrNull { directory.toPath().startsWith(it.toPath()) }
            ?: return directory
        val active = kubernetes(root, override).resolve(directory.relativeTo(layout))
        return ownership.resolveSource(ownership.identitySource(active, "ClickHouse migrations"), "ClickHouse migrations")
    }

    fun clickHouseKubeconfig(root: File, declaration: String): File {
        val configured = root.resolve(declaration).absoluteFile.normalize()
        if (configured.isFile || configured.name != "kubeconfig") return configured
        if (configured.parentFile !in kubernetesChoices(root)) return configured
        return kubernetes(root).resolve(configured.name)
    }

    fun project(root: File, name: String, record: (File) -> File = { it }): File? {
        val ownership = ExternalFolders(root)
        return ownership.preferredLocation("project/$name", "build.gradle.kts", record) ?: ownership.compositeDirectories()
            .mapNotNull { owner ->
                record(owner.resolve("settings.gradle.kts"))
                ExternalFolders(owner).projectDirectories()[name]
            }.singleOrNull()?.takeIf { record(it.resolve("build.gradle.kts")).isFile }
    }

    fun workers(root: File, record: (File) -> File = { it }): List<File> =
        (listOf(root) + ExternalFolders(root).compositeDirectories()).distinct().flatMap {
            ExternalFolders(it).selectedLocations("worker/", "wrangler.json", record)
        }.distinct()

    fun worker(root: File, name: String, fallback: String, record: (File) -> File = { it }): File {
        val ownership = ExternalFolders(root)
        val role = "worker/$name"
        return (listOf(root) + ownership.compositeDirectories()).distinct()
            .firstNotNullOfOrNull { ExternalFolders(it).preferredLocation(role, "wrangler.json", record) }
            ?: ownership.location(role, fallback, requiredFile = "wrangler.json", record = record)
    }
}
