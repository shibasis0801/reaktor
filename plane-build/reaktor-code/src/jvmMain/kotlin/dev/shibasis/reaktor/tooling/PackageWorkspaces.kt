package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.web.PnpmMembership
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files

/** Read authored package membership without resolving or installing dependencies. */
object PackageWorkspaces {
    fun paths(root: File, read: (File) -> String = { it.readText() }): List<String> {
        val yaml = root.resolve("pnpm-workspace.yaml")
        val pnpm = yaml.isFile
        val ownership = ExternalFolders(root)
        val patterns = if (pnpm) PnpmMembership.patterns(yaml, read) else {
            val manifest = root.resolve("package.json")
            val value = Json.parseToJsonElement(read(manifest)).jsonObject["workspaces"]
            val packages = if (value is JsonObject) value["packages"] else value
            (packages as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        }
        patterns.forEach { ownership.workspacePattern(it, pnpm) }
        val exclusions = patterns.filter { it.startsWith('!') }.map { matcher(it.drop(1)) }
        return patterns.filterNot { it.startsWith('!') }.flatMap { expand(root, it, ownership) }.distinct()
            .filter { path -> exclusions.none { it.matches(File(path).toPath()) } }.sorted()
    }

    private fun matcher(pattern: String) = FileSystems.getDefault().getPathMatcher("glob:$pattern")

    private fun expand(root: File, pattern: String, ownership: ExternalFolders): List<String> {
        val parts = pattern.split('/')
        val firstGlob = parts.indexOfFirst { part -> part.any { it in "*?[{" } }
        if (firstGlob < 0) {
            val manifest = ownership.resolve("$pattern/package.json", "Workspace manifest")
            return listOf(pattern).filter { manifest.isFile }
        }
        val base = root.resolve(parts.take(firstGlob).joinToString("/"))
        val match = matcher(pattern)
        val depth = if ("**" in parts) Int.MAX_VALUE else parts.size - firstGlob + 1
        return base.walkTopDown().maxDepth(depth).onEnter { directory ->
            directory.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) &&
                !Files.isSymbolicLink(directory.toPath()) &&
                (directory == base || directory.name !in setOf("node_modules", ".git", ".gradle", ".kotlin", "build", "dist"))
        }.filter { it.isDirectory && it.resolve("package.json").let { manifest ->
            manifest.isFile && manifest.canonicalFile.startsWith(root.canonicalFile)
        } }
            .map { it.relativeTo(root).invariantSeparatorsPath }.filter { match.matches(File(it).toPath()) }.toList()
    }
}
