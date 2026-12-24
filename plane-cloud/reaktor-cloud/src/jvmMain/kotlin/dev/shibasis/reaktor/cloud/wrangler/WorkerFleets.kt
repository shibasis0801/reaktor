package dev.shibasis.reaktor.cloud.wrangler

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.web.WorkerDeployable
import dev.shibasis.dependeasy.model.web.WorkerFleetContract
import dev.shibasis.dependeasy.model.workers.WorkerConfigurationLayout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Reads only the Kotlin-declared fleet and its final configurations. */
object WorkerFleets {
    fun readAll(root: File, record: (File) -> File = { it }): List<Pair<File, WorkerFleetContract>> =
        (listOf(root) + ExternalFolders(root).compositeDirectories()).distinct().mapNotNull { owner ->
            read(owner, record)?.let { owner to it }
        }

    fun read(root: File, record: (File) -> File = { it }): WorkerFleetContract? {
        val file = record(File(root, "build/dependeasy/contracts/cloudflare/fleet.json"))
        if (!file.isFile) return null
        require(file.length() <= 2_000_000) { "Worker fleet too large" }
        return Json.decodeFromString<WorkerFleetContract>(file.readText()).also { contract ->
            require(contract.schema == 1 && contract.defaultEnvironment != null)
            require(contract.workers.map { it.name }.distinct().size == contract.workers.size)
            require(contract.workers.map { it.node }.distinct().size == contract.workers.size)
        }
    }

    fun directory(root: File, worker: WorkerDeployable, record: (File) -> File = { it }): File {
        val ownership = ExternalFolders(root)
        return selectedDirectory(ownership, worker, ownership.resolve(worker.directory, "Worker directory"), record)
    }

    private fun selectedDirectory(ownership: ExternalFolders, worker: WorkerDeployable, directory: File, record: (File) -> File): File =
        record(ownership.selectedLocation(directory, "worker/${worker.name}", "wrangler.json", record))

    fun configuration(root: File, worker: WorkerDeployable, environment: String,
        record: (File) -> File = { it }): Pair<File, JsonObject> {
        val ownership = ExternalFolders(root)
        val directory = ownership.resolve(worker.directory, "Worker directory")
        val path = ownership.output(worker.configurations.getValue(environment))
        val declared = ownership.resolve(path, "Worker configuration")
        require(declared.toPath().startsWith(directory.toPath()))
        val selected = selectedDirectory(ownership, worker, directory, record)
        val file = WorkerConfigurationLayout.configuration(selected, declared.relativeTo(directory).invariantSeparatorsPath, record)
        require(file.isFile && file.length() <= 2_000_000) { "Declared worker configuration unavailable" }
        val config = Json.parseToJsonElement(file.readText()).jsonObject
        require(config["name"]?.jsonPrimitive?.content == worker.services.getValue(environment))
        return file to config
    }
}
