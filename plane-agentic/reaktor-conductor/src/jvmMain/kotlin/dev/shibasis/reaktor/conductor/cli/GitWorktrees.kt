package dev.shibasis.reaktor.conductor.cli

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * One git working tree discovered from `git worktree list --porcelain`.
 */
data class GitWorktree(
    val root: File,
    val branch: String?,
    val bare: Boolean = false,
) {
    val canonicalPath: String = runCatching { root.canonicalPath }.getOrDefault(root.path)

    val label: String
        get() = branch?.takeIf(String::isNotBlank) ?: root.name.ifBlank { canonicalPath }
}

/**
 * Discovers sibling git worktrees sharing the same common `.git` directory via a short-TTL
 * cached `git worktree list --porcelain` query.
 *
 * Non-git folders short-circuit without spawning `git` and return only the folder itself.
 */
object GitWorktrees {
    private const val CacheTtlMillis = 15_000L
    private const val FederatedCacheTtlMillis = 5_000L

    private data class FederatedKey(val canonicalRoot: String, val includeWorktreeRoot: Boolean)
    private class Cached(val at: Long, val worktreesStamp: Long, val entries: List<GitWorktree>)

    private val cache = ConcurrentHashMap<String, Cached>()
    private val federatedCache = ConcurrentHashMap<FederatedKey, Cached>()

    fun clearCache() {
        cache.clear()
        federatedCache.clear()
    }

    fun siblings(workspace: File, now: Long = System.currentTimeMillis()): List<GitWorktree> {
        val canonical = runCatching { workspace.canonicalFile }.getOrDefault(workspace)
        if (!canonical.exists()) return listOf(GitWorktree(canonical, null))
        val key = canonical.path
        val stamp = gitWorktreesStamp(canonical)
        cache[key]?.takeIf { it.worktreesStamp == stamp && now - it.at in 0 until CacheTtlMillis }?.let { return it.entries }
        val discovered = discover(canonical)
        val result = discovered.ifEmpty { listOf(GitWorktree(canonical, null)) }
        if (cache.size > 256) cache.clear()
        cache[key] = Cached(now, stamp, result)
        return result
    }

    /**
     * Resolves the corresponding workspace root in every sibling git worktree.
     *
     * When [workspace] is a subdirectory inside a worktree (for example a product folder inside
     * a monorepo worktree), each sibling contributes both its matching subdirectory (if present)
     * and the sibling worktree root itself when [includeWorktreeRoot] is true.
     */
    fun federatedRoots(
        workspace: File,
        now: Long = System.currentTimeMillis(),
        includeWorktreeRoot: Boolean = true,
    ): List<GitWorktree> {
        val canonical = runCatching { workspace.canonicalFile }.getOrDefault(workspace)
        val stamp = gitWorktreesStamp(canonical)
        val cacheKey = FederatedKey(canonical.path, includeWorktreeRoot)
        federatedCache[cacheKey]?.takeIf { it.worktreesStamp == stamp && now - it.at in 0 until FederatedCacheTtlMillis }
            ?.let { return it.entries }
        val trees = siblings(canonical, now)
        val current = trees
            .filter { tree -> canonical.path == tree.canonicalPath || canonical.path.startsWith("${tree.canonicalPath}/") }
            .maxByOrNull { it.canonicalPath.length }
            ?: return listOf(GitWorktree(canonical, null))
        val relative = canonical.path.removePrefix(current.canonicalPath).trimStart('/')
        val out = LinkedHashMap<String, GitWorktree>()
        out[canonical.path] = GitWorktree(canonical, current.branch)
        if (relative.isEmpty()) {
            trees.forEach { tree -> out.putIfAbsent(tree.canonicalPath, tree) }
        } else {
            trees.forEach { tree ->
                val scoped = runCatching { File(tree.root, relative).canonicalFile }.getOrDefault(File(tree.root, relative))
                if (scoped.isDirectory) out.putIfAbsent(scoped.path, GitWorktree(scoped, tree.branch))
                if (includeWorktreeRoot && tree.canonicalPath != current.canonicalPath && tree.root.isDirectory) {
                    out.putIfAbsent(tree.canonicalPath, tree)
                }
            }
        }
        val result = out.values.toList()
        if (federatedCache.size > 256) federatedCache.clear()
        federatedCache[cacheKey] = Cached(now, stamp, result)
        return result
    }

    fun worktreeOf(workspace: File, directory: String?, now: Long = System.currentTimeMillis()): GitWorktree? {
        val target = directory?.removePrefix("file://")?.trimEnd('/')?.takeIf(String::isNotEmpty) ?: return null
        return siblings(workspace, now)
            .filter { tree -> target == tree.canonicalPath || target.startsWith("${tree.canonicalPath}/") }
            .maxByOrNull { it.canonicalPath.length }
    }

    internal fun parsePorcelain(output: String): List<GitWorktree> {
        val result = mutableListOf<GitWorktree>()
        var path: String? = null
        var branch: String? = null
        var bare = false
        fun flush() {
            val current = path ?: return
            val dir = runCatching { File(current).canonicalFile }.getOrDefault(File(current))
            result += GitWorktree(dir, branch, bare)
            path = null
            branch = null
            bare = false
        }
        output.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> flush()
                line.startsWith("worktree ") -> {
                    flush()
                    path = line.removePrefix("worktree ").trim()
                }
                line.startsWith("branch ") -> {
                    val ref = line.removePrefix("branch ").trim()
                    branch = ref.removePrefix("refs/heads/").takeIf(String::isNotBlank)
                }
                line == "bare" -> bare = true
                line == "detached" -> if (branch == null) branch = "detached"
            }
        }
        flush()
        return result
    }

    private fun discover(directory: File): List<GitWorktree> {
        if (!hasGitAncestor(directory)) return emptyList()
        return runCatching {
            val process = ProcessBuilder("git", "-C", directory.path, "worktree", "list", "--porcelain")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val text = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return emptyList()
            }
            if (process.exitValue() != 0) return emptyList()
            parsePorcelain(text).filter { !it.bare && it.root.isDirectory }
        }.getOrDefault(emptyList())
    }

    private fun hasGitAncestor(folder: File): Boolean = findGitMarker(folder) != null

    private fun findGitMarker(folder: File): File? =
        generateSequence(folder) { it.parentFile }.take(64).map { File(it, ".git") }.firstOrNull(File::exists)

    private fun gitWorktreesStamp(folder: File): Long = runCatching {
        val marker = findGitMarker(folder) ?: return@runCatching 0L
        if (marker.isDirectory) {
            val worktrees = File(marker, "worktrees")
            (worktrees.lastModified() * 31L) xor marker.lastModified()
        } else if (marker.isFile && marker.length() <= 4096L) {
            val line = marker.bufferedReader(Charsets.UTF_8).use { it.readLine() }?.trim().orEmpty()
            val raw = line.removePrefix("gitdir:").trim()
            if (raw.isEmpty() || !line.startsWith("gitdir:")) return@runCatching marker.lastModified()
            val gitDir = File(raw).let { if (it.isAbsolute) it else File(marker.parentFile, raw) }
            val worktreesDir = gitDir.parentFile
            ((worktreesDir?.lastModified() ?: 0L) * 31L) xor marker.lastModified()
        } else {
            0L
        }
    }.getOrDefault(0L)
}
