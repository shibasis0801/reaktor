package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.io.files.DurableFiles
import dev.shibasis.reaktor.io.files.Sync
import dev.shibasis.reaktor.mcp.McpCatalogue
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

class McpCatalogueFile(private val directory: Path) {
    fun read(scope: String): McpCatalogue? =
        runCatching { Json.decodeFromString(McpCatalogue.serializer(), Files.readString(path(scope))) }.getOrNull()

    @Synchronized fun write(scope: String, catalogue: McpCatalogue) {
        val target = path(scope)
        val text = CatalogueJson.encodeToString(McpCatalogue.serializer(), catalogue)
        if (runCatching { Files.readString(target) }.getOrNull() == text) return
        DurableFiles.replace(target, text, sync = Sync.None, ownerOnly = true)
    }

    private fun path(scope: String): Path = directory.resolve(scope.replace(Unsafe, "_") + ".json")

    private companion object {
        val CatalogueJson = Json { encodeDefaults = true }
        val Unsafe = Regex("[^A-Za-z0-9._-]")
    }
}
