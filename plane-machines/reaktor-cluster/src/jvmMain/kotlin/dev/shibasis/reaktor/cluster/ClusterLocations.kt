package dev.shibasis.reaktor.cluster

import java.nio.file.Files
import java.nio.file.Path

object ClusterLocations {
    /** [workspace] is the directory containing the project repositories, normally ~/dev. */
    fun state(workspace: Path = Path.of(System.getProperty("user.home"), "dev")): Path {
        val root = workspace.toAbsolutePath().normalize()
        fun candidates(path: Path) = listOfNotNull(path.resolve(".remote-dev"), path.parent?.resolve("other/.remote-dev"))
        val paths = candidates(root) + controlWorkspace(root)?.let(::candidates).orEmpty()
        return paths.firstOrNull { Files.isRegularFile(it.resolve("config.json")) }
            ?: paths.firstOrNull(Files::isDirectory) ?: paths.first()
    }

    private fun controlWorkspace(root: Path): Path? = runCatching {
        val marker = root.resolve(".git")
        if (!Files.isRegularFile(marker)) return null
        val entry = Files.readString(marker).trim()
        if (!entry.startsWith("gitdir: ")) return null
        val gitdir = root.resolve(entry.removePrefix("gitdir: ")).normalize()
        val common = gitdir.resolve(Files.readString(gitdir.resolve("commondir")).trim()).toRealPath()
        common.parent.takeIf { common.fileName.toString() == ".git" }
    }.getOrNull()

    fun workspace(state: Path): Path {
        val parent = state.toAbsolutePath().normalize().parent
        val retained = parent.parent?.resolve("dev")
        return if (parent.fileName?.toString() == "other" && retained != null && Files.isDirectory(retained)) retained else parent
    }
}
