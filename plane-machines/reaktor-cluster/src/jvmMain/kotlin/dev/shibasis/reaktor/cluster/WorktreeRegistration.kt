package dev.shibasis.reaktor.cluster

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class WorktreeRegistration(
    val identity: String,
    val checkoutParent: Path,
    val projects: Set<String>,
    val gitRoots: Set<Path>,
)

private val registrationName = Regex("[0-9a-f]{64}\\.json")

internal fun worktreeRegistration(
    file: Path,
    workspace: Path,
    projects: Collection<String>,
    commands: ClusterCommands,
    read: (Path) -> JsonObject,
): WorktreeRegistration? {
    if (!registrationName.matches(file.fileName.toString()) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
    return runCatching {
        val rows = read(file)["roots"] as JsonArray
        require(rows.size in 1..16)
        val pairs = rows.map { row ->
            row as JsonObject
            val source = row.path("source")
            val checkout = row.path("path")
            require(source.parent == workspace && source.fileName == checkout.fileName && source != checkout)
            require(Files.isDirectory(checkout, NOFOLLOW_LINKS) && checkout.toRealPath() == checkout)
            source to checkout
        }
        require(pairs.map { it.first.fileName }.toSet().size == pairs.size)
        val parent = pairs.map { it.second.parent }.distinct().single()
        val roots = pairs.associate { (source, checkout) ->
            val sourceDirectory = if (Files.notExists(source, NOFOLLOW_LINKS)) workspace else source
            require(Files.isDirectory(sourceDirectory, NOFOLLOW_LINKS) && sourceDirectory.toRealPath() == sourceDirectory)
            val (sourceTop, sourceCommon) = gitFolder(sourceDirectory, commands)
            val (top, common) = gitFolder(checkout, commands)
            val prefix = sourceTop.relativize(source)
            require(common == sourceCommon && Files.isRegularFile(top.resolve(".git"), NOFOLLOW_LINKS) &&
                (prefix.toString().isEmpty() || prefix.nameCount == 1) && top.resolve(prefix) == checkout)
            source.fileName.toString() to top
        }
        val managed = roots.filterKeys { it in projects }
        val gitRoots = managed.values.toSet()
        require(gitRoots.isNotEmpty() && gitRoots.containsAll(roots.values))
        WorktreeRegistration(file.fileName.toString().removeSuffix(".json"), parent, managed.keys, gitRoots)
    }.getOrNull()
}

private fun JsonObject.path(key: String): Path = Path.of((get(key) as JsonPrimitive).content).also {
    require(it.isAbsolute && it.normalize() == it)
}

private fun gitFolder(directory: Path, commands: ClusterCommands): Pair<Path, Path> =
    commands.run(listOf("git", "-C", directory.toString(), "rev-parse", "--path-format=absolute", "--show-toplevel", "--git-common-dir"), 5)
        .also { require(it.exitCode == 0) }.output.trim().lines()
        .also { require(it.size == 2) }.let { (top, common) -> Path.of(top).toRealPath() to Path.of(common).toRealPath() }
