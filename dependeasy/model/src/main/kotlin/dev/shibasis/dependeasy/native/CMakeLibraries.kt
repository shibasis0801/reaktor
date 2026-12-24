package dev.shibasis.dependeasy.native

import dev.shibasis.dependeasy.model.nativebuild.NativeContract
import kotlinx.serialization.json.*
import java.io.File

/** CMake owns the configured target graph. Old archives on disk are not declarations. */
object CMakeLibraries {
    const val MANIFEST = "static-libraries.json"

    fun request(build: File) {
        build.resolve(".cmake/api/v1/query/client-dependeasy/codemodel-v2").apply {
            parentFile.mkdirs()
            writeText("")
        }
    }

    fun record(
        build: File,
        target: String,
        configuration: String,
        importedLibraries: List<NativeContract.Library> = emptyList(),
        rootLinks: List<String> = emptyList(),
    ) {
        val reply = build.resolve(".cmake/api/v1/reply")
        val index = reply.listFiles().orEmpty().filter { it.name.startsWith("index-") && it.extension == "json" }.maxByOrNull { it.name }
            ?: error("CMake did not produce a codemodel reply for $target")
        val model = read(reply.resolve(read(index).getValue("objects").jsonArray
            .map { it.jsonObject }.single { it.text("kind") == "codemodel" }.text("jsonFile")))
        val configurations = model.getValue("configurations").jsonArray.map { it.jsonObject }
        val selected = configurations.singleOrNull { it.text("name") == configuration }
            ?: configurations.singleOrNull { it.text("name").isEmpty() }
            ?: error("CMake configuration '$configuration' is unavailable for $target")
        val targets = selected.getValue("targets").jsonArray.map { it.jsonObject }
        val byId = targets.associateBy { it.text("id") }
        val root = targets.singleOrNull { it.text("name") == target }
            ?: error("CMake target '$target' is unavailable")
        val rootNode = read(reply.resolve(root.text("jsonFile")))
        val rootArtifact = rootNode.entries("artifacts").singleOrNull()?.let { build.resolve(it.text("path")).canonicalPath }
        val pending = ArrayDeque<String>().apply { add(root.text("id")) }
        val visited = mutableSetOf<String>()
        val libraries = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            val node = read(reply.resolve(byId.getValue(id).text("jsonFile")))
            if (node.text("type") == "STATIC_LIBRARY") {
                node.entries("artifacts").forEach { artifact ->
                    val file = build.resolve(artifact.text("path")).canonicalFile
                    require(file.isFile) { "CMake archive is missing for ${node.text("name")}: $file" }
                    libraries.add(file.path)
                }
            }
            node.entries("dependencies").forEach { pending.add(it.text("id")) }
        }
        if (importedLibraries.isNotEmpty()) {
            val byName = buildMap<String, NativeContract.Library> {
                importedLibraries.forEach { lib ->
                    put(lib.target, lib)
                    lib.aliases.forEach { alias -> put(alias, lib) }
                }
            }
            val queue = ArrayDeque<String>().apply { addAll(rootLinks) }
            val seen = mutableSetOf<String>()
            while (queue.isNotEmpty()) {
                val name = queue.removeFirst()
                val lib = byName[name] ?: continue
                if (!seen.add(lib.target)) continue
                if (lib.kind == "STATIC" && lib.artifact.isNotBlank()) {
                    val file = File(lib.artifact).canonicalFile
                    require(file.isFile) { "Imported native archive is missing for ${lib.target}: $file" }
                    libraries.add(file.path)
                }
                lib.links.forEach { queue.add(it) }
            }
        }
        val manifest = buildJsonObject {
            put("schemaVersion", 1); put("target", target); put("configuration", configuration)
            put("kind", rootNode.text("type")); rootArtifact?.let { put("artifact", it) }
            putJsonArray("libraries") { libraries.sorted().forEach { add(it) } }
        }
        build.resolve(MANIFEST).writeText(Json.encodeToString(manifest) + "\n")
    }

    fun primary(manifest: File): NativeContract.Library {
        val value = read(manifest)
        require(value.getValue("schemaVersion").jsonPrimitive.int == 1) { "Unsupported native library manifest" }
        val kind = when(value.text("kind")) { "STATIC_LIBRARY" -> "STATIC"; "SHARED_LIBRARY" -> "SHARED"; else -> error("Native dependency is not a library") }
        val raw = value.text("artifact")
        val artifact = if (File(raw).isAbsolute) File(raw) else manifest.parentFile.resolve(raw)
        require(artifact.isFile) { "Native dependency artifact is missing: $artifact" }
        return NativeContract.Library(value.text("target"), kind, artifact.path)
    }

    fun archives(manifest: File): List<File> {
        val value = read(manifest)
        require(value.getValue("schemaVersion").jsonPrimitive.int == 1) { "Unsupported native library manifest: $manifest" }
        return value.getValue("libraries").jsonArray.map { entry ->
            val raw = entry.jsonPrimitive.content
            if (File(raw).isAbsolute) File(raw) else manifest.parentFile.resolve(raw)
        }
    }

    private fun read(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.entries(key: String) = get(key)?.jsonArray?.map { it.jsonObject }.orEmpty()
}
