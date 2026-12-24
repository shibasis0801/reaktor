package dev.shibasis.reaktor.conductor.workspace.service

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

data class AgentWorkspaceFolder(val root: File, val folder: File) {
    companion object {
        fun registered(requested: String, home: File = File(System.getProperty("user.home"))): AgentWorkspaceFolder =
            resolve(requested, AgentServiceHost.hosted(AgentServiceHost.directory(home)).map { File(it.root) })

        fun resolve(requested: String, roots: List<File>): AgentWorkspaceFolder {
            val path = runCatching { Path.of(requested) }.getOrNull()
            require(path != null && path.isAbsolute && path.none { it.toString() == ".." }) {
                "folder must be an absolute path without parent traversal"
            }
            val lexical = path.normalize()
            val canonicalRoots = roots.map { it.canonicalFile.toPath() }
            val directRoot = canonicalRoots.asSequence().filter(lexical::startsWith).maxByOrNull(Path::getNameCount)
            if (directRoot != null) {
                val real = runCatching { lexical.toRealPath() }.getOrNull()
                require(real != null && real.startsWith(directRoot) && Files.isDirectory(real)) {
                    "The requested folder does not exist inside its registered workspace"
                }
                val owner = canonicalRoots.filter(real::startsWith).maxByOrNull(Path::getNameCount)
                require(owner == directRoot) { "The resolved folder belongs to a different workspace" }
                val nestedGit = generateSequence(real) { it.parent }.takeWhile { it != directRoot }
                    .firstOrNull { !Files.notExists(it.resolve(".git"), LinkOption.NOFOLLOW_LINKS) }
                if (nestedGit != null) {
                    val rootCommon = gitCommonDir(directRoot)
                    val nestedCommon = gitWorktreeCommonDir(nestedGit)
                    require(rootCommon != null && nestedCommon == rootCommon) {
                        "The requested folder belongs to an unregistered worktree"
                    }
                }
                return AgentWorkspaceFolder(directRoot.toFile(), real.toFile())
            }
            val real = runCatching { lexical.toRealPath() }.getOrNull()
            if (real == null || !Files.isDirectory(real) || canonicalRoots.any(real::startsWith)) {
                error("The requested folder is outside the kernel's workspaces")
            }
            val worktree = enclosingGitWorktree(real)
                ?: error("The requested folder is outside the kernel's workspaces")
            val lexicalWorktree = enclosingGitWorktree(lexical)
            val lexicalRootReal = lexicalWorktree?.first?.let { runCatching { it.toRealPath() }.getOrNull() }
            require(
                lexicalWorktree != null &&
                    lexicalRootReal == worktree.first &&
                    !Files.isSymbolicLink(lexicalWorktree.first) &&
                    generateSequence(lexical) { it.parent }.takeWhile { it != lexicalWorktree.first }
                        .none { Files.isSymbolicLink(it) },
            ) {
                "The requested folder does not exist inside its registered workspace"
            }
            val matchingRoots = canonicalRoots.filter { gitCommonDir(it) == worktree.second }
            val owner = matchingRoots.firstOrNull { !Files.notExists(it.resolve(".git"), LinkOption.NOFOLLOW_LINKS) }
                ?: matchingRoots.minByOrNull(Path::getNameCount)
                ?: error("The requested folder is outside the kernel's workspaces")
            return AgentWorkspaceFolder(owner.toFile(), real.toFile())
        }

        private fun enclosingGitWorktree(directory: Path): Pair<Path, Path>? =
            generateSequence(directory) { it.parent }.firstNotNullOfOrNull { ancestor ->
                gitWorktreeCommonDir(ancestor)?.let { common -> ancestor to common }
            }

        private fun gitCommonDir(directory: Path): Path? =
            generateSequence(directory) { it.parent }.firstNotNullOfOrNull { ancestor ->
                val marker = ancestor.resolve(".git")
                when {
                    Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS) -> runCatching { marker.toRealPath() }.getOrNull()
                    Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) -> gitWorktreeCommonDir(ancestor)
                    else -> null
                }
            }

        private fun gitWorktreeCommonDir(directory: Path): Path? {
            val marker = directory.resolve(".git")
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return null
            val content = runCatching { Files.readString(marker) }.getOrNull() ?: return null
            val line = content.lineSequence().map(String::trim).firstOrNull { it.startsWith("gitdir:", ignoreCase = true) }
                ?: return null
            val target = line.substringAfter(':').trim().takeIf(String::isNotEmpty) ?: return null
            val gitDir = runCatching { directory.resolve(target).normalize().toRealPath() }.getOrNull() ?: return null
            if (!Files.isDirectory(gitDir)) return null
            val commondirFile = gitDir.resolve("commondir")
            val common = if (Files.isRegularFile(commondirFile)) {
                val rel = runCatching { Files.readString(commondirFile).trim() }.getOrNull().orEmpty()
                if (rel.isEmpty()) gitDir else runCatching { gitDir.resolve(rel).normalize().toRealPath() }.getOrNull()
            } else if (gitDir.parent?.fileName?.toString() == "worktrees" && gitDir.parent?.parent != null) {
                runCatching { gitDir.parent.parent.toRealPath() }.getOrNull()
            } else {
                gitDir
            }
            return common?.takeIf { Files.isDirectory(it) }
        }
    }
}
