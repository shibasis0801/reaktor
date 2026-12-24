package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.SourceManifest
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidate
import dev.shibasis.reaktor.conductor.workspace.board.AgentGraphSubject
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.store.LocalAgentArtifacts
import dev.shibasis.reaktor.conductor.workspace.target
import dev.shibasis.reaktor.tooling.gradleSourceRoots
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Captures working files, not just HEAD. A budget miss prevents an acceptance claim. */
class SourceCandidates(private val root: File, private val artifacts: LocalAgentArtifacts) {
    private var materializedRoots: List<File>? = null
    private val folder by lazy { GitFolder.of(root) }
    private val inputPaths by lazy { CandidateSourceInputs.paths(root, folder?.prefix.orEmpty()) }
    private val snapshotCacheKey by lazy { "${root.canonicalPath}\u0000${artifacts.cacheKey}\u0000${materializedRoots?.joinToString(",") { it.path }.orEmpty()}" }

    private data class CachedSnapshot(
        val capturedAt: Instant,
        val base: String?,
        val metadataFingerprint: String,
        val candidate: AgentCandidate,
    )

    private companion object {
        val snapshotCache = java.util.concurrent.ConcurrentHashMap<String, CachedSnapshot>()
        const val MAX_CACHED_SNAPSHOTS = 32
    }

    private sealed interface StatEntry {
        data class Outside(val name: String) : StatEntry
        data class Symlink(val name: String, val target: String) : StatEntry
        data class Gitlink(val name: String, val revision: String?, val dirty: Boolean, val initialized: Boolean) : StatEntry
        data class Deleted(val name: String) : StatEntry
        data class NonFile(val name: String, val nestedRepo: Boolean) : StatEntry
        data class Large(val name: String, val size: Long) : StatEntry
        data class Regular(
            val name: String,
            val file: File,
            val size: Long,
            val modifiedMillis: Long,
            val modifiedInstant: Instant,
            val fileKey: String,
            val executable: Boolean,
        ) : StatEntry
    }

    internal constructor(root: File, artifacts: LocalAgentArtifacts, roots: List<File>) : this(root, artifacts) {
        require(roots.size in 1..16 && roots.any { it.canonicalFile == root.canonicalFile })
        materializedRoots = roots.map(File::getCanonicalFile).distinct()
    }
    fun capture(subjects: List<AgentGraphSubject> = emptyList()): AgentCandidate = capture(subjects, mutableSetOf())
    private fun capture(subjects: List<AgentGraphSubject>, visited: MutableSet<String>): AgentCandidate {
        visited += root.canonicalPath
        val captureStarted = Instant.now()
        val notices = mutableListOf<String>()
        val ioThreads = minOf(8, Runtime.getRuntime().availableProcessors()).coerceAtLeast(2)
        val gitPool = Executors.newFixedThreadPool(3) { task ->
            Thread(task, "source-candidates-git").apply { isDaemon = true }
        }
        val base: String?
        val stages: String?
        val untrackedRaw: String?
        try {
            val baseFuture = gitPool.submit(Callable { git("rev-parse", "HEAD")?.trim() })
            val stageFuture = gitPool.submit(Callable { git(*(listOf("ls-files", "--stage", "-z", "--") + inputPaths).toTypedArray()) })
            val untrackedFuture = gitPool.submit(Callable { git(*(listOf("ls-files", "-z", "--others", "--exclude-standard", "--") + inputPaths).toTypedArray()) })
            base = baseFuture.get()
            stages = stageFuture.get()
            untrackedRaw = untrackedFuture.get()
        } finally {
            gitPool.shutdownNow()
        }
        if (stages == null) notices += "Git source modes unavailable"
        if (stages == null || untrackedRaw == null) notices += "Git source inventory unavailable"
        val stageRecords = stages.orEmpty().split('\u0000').filter { '\t' in it }
        val gitlinks = stageRecords
            .filter { it.startsWith("160000 ") }
            .associate { it.substringAfter('\t') to it.substringBefore('\t').split(' ')[1] }
        val untracked = untrackedRaw.orEmpty().split('\u0000').filter { it.isNotEmpty() }
        val names = (stageRecords.map { it.substringAfter('\t') } + untracked)
            .filter { it.isNotEmpty() }.distinct().sorted()

        val rootPath = root.toPath().normalize()
        fun statOne(name: String): StatEntry {
            val file = File(root, name)
            val path = file.toPath()
            if (!path.normalize().startsWith(rootPath)) return StatEntry.Outside(name)
            val attrs = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                null
            } catch (_: java.io.IOException) {
                null
            }
            if (attrs != null && attrs.isSymbolicLink) {
                return StatEntry.Symlink(name, Files.readSymbolicLink(path).toString())
            }
            if (name in gitlinks) {
                val initialized = File(file, ".git").exists()
                val revision = if (initialized) git("-C", file.canonicalPath, "rev-parse", "HEAD")?.trim() else gitlinks[name]
                val dirty = if (initialized) {
                    val status = git("-C", file.canonicalPath, "status", "--porcelain=v1", "--untracked-files=all")
                    status == null || status.isNotBlank()
                } else false
                return StatEntry.Gitlink(name, revision, dirty, initialized)
            }
            if (attrs == null) return StatEntry.Deleted(name)
            if (!attrs.isRegularFile) return StatEntry.NonFile(name, File(file, ".git").exists())
            val size = attrs.size()
            if (size > CONTENT_LIMIT) return StatEntry.Large(name, size)
            return StatEntry.Regular(
                name = name,
                file = file,
                size = size,
                modifiedMillis = attrs.lastModifiedTime().toMillis(),
                modifiedInstant = attrs.lastModifiedTime().toInstant(),
                fileKey = attrs.fileKey()?.toString().orEmpty(),
                executable = file.canExecute(),
            )
        }

        val entries: List<StatEntry> = if (names.size < 64) {
            names.map(::statOne)
        } else {
            val statPool = Executors.newFixedThreadPool(ioThreads) { task ->
                Thread(task, "source-candidates-stat").apply { isDaemon = true }
            }
            try {
                val chunkSize = ((names.size + ioThreads - 1) / ioThreads).coerceAtLeast(32)
                names.chunked(chunkSize).map { chunk ->
                    statPool.submit(Callable { chunk.map(::statOne) })
                }.flatMap { it.get() }
            } finally {
                statPool.shutdownNow()
            }
        }

        val declared = if (materializedRoots == null) gradleSourceRoots(root) else null
        if (declared?.unresolved == true) notices += "Dynamic included-build roots require an evaluated build graph"
        val outside = (materializedRoots ?: requireNotNull(declared).roots).map(File::getCanonicalFile).distinct()
            .filter { it.canonicalPath !in visited && !it.toPath().startsWith(root.canonicalFile.toPath()) }
        val dependencies = outside.filter { dependency -> outside.none { it != dependency && dependency.toPath().startsWith(it.toPath()) } }
        val captured = dependencies.take((16 - visited.size).coerceAtLeast(0)).mapNotNull { dependency ->
            if (!dependency.isDirectory) { notices += "Missing included source root: ${dependency.path}"; null }
            else (materializedRoots?.let { SourceCandidates(dependency, artifacts, it) } ?: SourceCandidates(dependency, artifacts)).capture(emptyList(), visited)
        }

        val metaHash = MessageDigest.getInstance("SHA-256")
        metaHash.update((base ?: "<null>").toByteArray()); metaHash.update(0)
        for (entry in entries) {
            when (entry) {
                is StatEntry.Outside -> metaHash.update("O:${entry.name}\u0000".toByteArray())
                is StatEntry.Symlink -> metaHash.update("L:${entry.name}\u0000${entry.target}\u0000".toByteArray())
                is StatEntry.Gitlink -> metaHash.update("G:${entry.name}\u0000${entry.revision}\u0000${entry.dirty}\u0000${entry.initialized}\u0000".toByteArray())
                is StatEntry.Deleted -> metaHash.update("D:${entry.name}\u0000".toByteArray())
                is StatEntry.NonFile -> metaHash.update("N:${entry.name}\u0000${entry.nestedRepo}\u0000".toByteArray())
                is StatEntry.Large -> metaHash.update("B:${entry.name}\u0000${entry.size}\u0000".toByteArray())
                is StatEntry.Regular -> metaHash.update("R:${entry.name}\u0000${entry.size}\u0000${entry.modifiedInstant.epochSecond}:${entry.modifiedInstant.nano}\u0000${entry.fileKey}\u0000${entry.executable}\u0000".toByteArray())
            }
        }
        captured.forEach { child ->
            metaHash.update("C:${child.workspaceRoot}\u0000${child.id}\u0000${child.complete}\u0000".toByteArray())
        }
        val metadataFingerprint = metaHash.digest().joinToString("") { "%02x".format(it) }

        val previous = snapshotCache[snapshotCacheKey]
        val previousDiff = previous?.candidate?.diff
        if (previous != null && notices.isEmpty() && base != null &&
            previous.base == base && previous.metadataFingerprint == metadataFingerprint &&
            (previousDiff == null || artifacts.contains(previousDiff)) &&
            dependencies.size == captured.size
        ) {
            val racyCutoff = previous.capturedAt.minusSeconds(2)
            val anyRacy = entries.any { it is StatEntry.Regular && !it.modifiedInstant.isBefore(racyCutoff) }
            if (!anyRacy) {
                return previous.candidate.copy(observedAt = System.currentTimeMillis(), subjects = subjects)
            }
        }

        val hash = MessageDigest.getInstance("SHA-256")
        var remaining = 512_000_000L
        var bulky = 0
        fun hashSingleFile(entry: StatEntry.Regular, prefetched: ByteArray?) {
            hash.update(if (entry.executable) 1 else 0)
            if (prefetched != null) {
                remaining -= prefetched.size
                if (remaining < 0) {
                    notices += "Source grew beyond capture budget: ${entry.name}"
                } else {
                    hash.update(prefetched)
                }
                val after = entry.file.lastModified() to entry.file.length()
                if (entry.modifiedMillis to entry.size != after) {
                    notices += "Source changed during capture: ${entry.name}"
                }
                return
            }
            val before = entry.file.lastModified() to entry.file.length()
            try {
                entry.file.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        remaining -= count
                        if (remaining < 0) { notices += "Source grew beyond capture budget: ${entry.name}"; break }
                        hash.update(buffer, 0, count)
                    }
                }
            } catch (_: java.io.IOException) { notices += "Source changed during capture: ${entry.name}" }
            if (before != entry.file.lastModified() to entry.file.length()) notices += "Source changed during capture: ${entry.name}"
        }

        val readPool = if (entries.size >= 64) Executors.newFixedThreadPool(ioThreads) { task ->
            Thread(task, "source-candidates-read").apply { isDaemon = true }
        } else null
        try {
            val batchSize = 128
            var index = 0
            while (index < entries.size) {
                val end = minOf(index + batchSize, entries.size)
                val slice = entries.subList(index, end)
                val prefetched = readPool?.let { pool ->
                    slice.map { entry ->
                        if (entry is StatEntry.Regular && entry.size <= 262_144L) {
                            pool.submit(Callable<ByteArray?> {
                                runCatching { Files.readAllBytes(entry.file.toPath()) }.getOrNull()
                            })
                        } else null
                    }
                }
                for (i in slice.indices) {
                    val entry = slice[i]
                    if (entry is StatEntry.Outside) {
                        hash.update(entry.name.toByteArray()); hash.update(0)
                        notices += "Source outside workspace: ${entry.name}"
                        continue
                    }
                    when (entry) {
                        is StatEntry.Symlink -> {
                            hash.update(entry.name.toByteArray()); hash.update(0)
                            hash.update(entry.target.toByteArray())
                        }
                        is StatEntry.Gitlink -> {
                            hash.update(entry.name.toByteArray()); hash.update(0)
                            if (entry.revision == null) notices += "Submodule revision unavailable: ${entry.name}"
                            else hash.update(entry.revision.toByteArray())
                            if (entry.initialized && entry.dirty) {
                                notices += "Submodule source is not clean: ${entry.name}; commit its source before isolation"
                            }
                        }
                        is StatEntry.Deleted -> {
                            hash.update(entry.name.toByteArray()); hash.update(0)
                            hash.update("deleted".toByteArray())
                        }
                        is StatEntry.NonFile -> {
                            hash.update(entry.name.toByteArray()); hash.update(0)
                            notices += if (entry.nestedRepo) "Unregistered nested repository source: ${entry.name}" else "Non-file source: ${entry.name}"
                        }
                        is StatEntry.Large -> {
                            hash.update(entry.name.toByteArray()); hash.update(0)
                            hash.update("size:${entry.size}".toByteArray()); bulky++
                        }
                        is StatEntry.Regular -> {
                            hash.update(entry.name.toByteArray()); hash.update(0)
                            if (entry.size > remaining) {
                                notices += "Source capture budget exceeded at ${entry.name}"
                            } else {
                                val bytes = prefetched?.get(i)?.get()
                                hashSingleFile(entry, bytes)
                            }
                        }
                        is StatEntry.Outside -> Unit
                    }
                    hash.update(0)
                }
                index = end
            }
        } finally {
            readPool?.shutdownNow()
        }

        captured.forEach { child ->
            hash.update(child.id.toByteArray())
            if (!child.complete) {
                val depName = File(child.workspaceRoot).name
                notices += child.notices.map { notice -> "$depName: $notice" }
            }
        }
        if (dependencies.size > captured.size) notices += "Included source coverage is incomplete"
        val sourceDigest = hash.digest().joinToString("") { "%02x".format(it) }

        val diffPool = Executors.newFixedThreadPool(2) { task ->
            Thread(task, "source-candidates-diff").apply { isDaemon = true }
        }
        val changedOutput: String?
        val diff: String?
        try {
            val changedFuture = diffPool.submit(Callable {
                git(*(listOf("diff", "--relative", "--name-only", "-z", base ?: "--cached", "--") + inputPaths).toTypedArray())
            })
            val diffFuture = diffPool.submit(Callable {
                git(*(listOf("diff", "--relative", "--no-ext-diff", "--no-textconv", "--no-color", base ?: "--cached", "--") + inputPaths).toTypedArray())
            })
            changedOutput = changedFuture.get()
            diff = diffFuture.get()
        } finally {
            diffPool.shutdownNow()
        }
        val changed = (changedOutput ?: "").split('\u0000') + untracked
        val additions = StringBuilder()
        var diffBytes = diff?.toByteArray()?.size ?: 0
        if (untracked.isNotEmpty()) {
            java.util.concurrent.Executors.newFixedThreadPool(4).use { workers ->
                for (batch in untracked.take(200).chunked(4)) {
                    val pending = batch.map { name -> workers.submit(java.util.concurrent.Callable {
                        git("diff", "--no-index", "--no-ext-diff", "--no-textconv", "--no-color", "--", "/dev/null", name)
                    }) }
                    for ((name, result) in batch.zip(pending)) {
                        val addition = result.get()
                        if (addition == null) { notices += "New-file diff unavailable: $name"; continue }
                        diffBytes += addition.toByteArray().size
                        if (diffBytes > 16_000_000) { notices += "New-file diff budget exceeded"; break }
                        additions.append(addition)
                    }
                    if (diffBytes > 16_000_000) break
                }
            }
        }
        if (untracked.size > 200) notices += "New-file diff budget exceeded"
        if (diff == null) notices += "Diff unavailable or over 16 MB"
        if (base == null) notices += "No base commit; initial source has no committed baseline"
        val combinedDiff = diff?.let { local -> local + additions + captured.joinToString("") { child ->
            "\n# Included source root: ${child.workspaceRoot}\n" + child.diff?.let(artifacts::text).orEmpty()
        } }
        val diffArtifact = combinedDiff?.let {
            if (it.toByteArray().size > 16_000_000) { notices += "Combined diff exceeds 16 MB"; null } else artifacts.put(it, "source-diff")
        }
        val allChanged = changed.filter { it.isNotBlank() } + captured.flatMap { child ->
            val prefix = File(child.workspaceRoot).relativeTo(root.canonicalFile).path
            child.changedFiles.map { "$prefix/$it" }
        }
        val result = AgentCandidate(digest(root.canonicalPath + "\n" + base + "\n" + sourceDigest), root.canonicalPath,
            base, sourceDigest, System.currentTimeMillis(), allChanged.distinct(),
            diffArtifact, notices.isEmpty(), notices.distinct().take(100), subjects,
            sourceRoots = (listOf(root.canonicalPath) + captured.flatMap { it.sourceRoots }).distinct(),
            // Deliberately not a notice: a repository with one committed PDF would otherwise be
            // permanently incomplete, and incomplete is what blocks an acceptance claim. This is a
            // narrower statement — the bytes of these files are outside the revision — and it
            // belongs in what the packet says the snapshot cannot see, not in what voids it.
            fingerprintedBySize = bulky + captured.sumOf { it.fingerprintedBySize })
        if (result.complete && base != null) {
            if (snapshotCache.size >= MAX_CACHED_SNAPSHOTS) snapshotCache.clear()
            snapshotCache[snapshotCacheKey] = CachedSnapshot(captureStarted, base, metadataFingerprint, result)
        }
        return result
    }
    /**
     * The diff for [paths] alone: what one turn did, rather than how the checkout differs from HEAD.
     *
     * [capture] answers the second question, which is the right one for a candidate and useless for
     * review — in a repository carrying other uncommitted work it buries a twenty-line change under
     * deleted images and unrelated config. A reviewer who cannot cheaply see what a task changed
     * ends up trusting the executor's description of it, which is the one thing this seat exists to
     * avoid.
     *
     * Still measured against HEAD, so a file the turn edited that the operator had *also* edited
     * before it started shows both changes. Only a task-local overlay fixes that; this fixes the
     * much larger half, which is the hundred files the turn never touched at all.
     */
    fun diffOf(paths: List<String>): ScopedDiff {
        val notices = mutableListOf<String>()
        val wanted = paths.filter { it.isNotBlank() }.distinct().sorted()
        if (wanted.isEmpty()) return ScopedDiff("", emptyList())
        val bounded = wanted.take(SCOPE_LIMIT)
        if (wanted.size > bounded.size) notices += "Diff scoped to the first ${bounded.size} of ${wanted.size} changed paths"
        val untracked = (git(*(listOf("ls-files", "-z", "--others", "--exclude-standard", "--") + inputPaths).toTypedArray()) ?: "")
            .split(NUL).filter { it.isNotEmpty() }.toSet()
        val base = git("rev-parse", "HEAD")?.trim() ?: "--cached"
        val text = StringBuilder()
        // Chunked because a path list is argv, and a turn that touches hundreds of files would
        // otherwise run into the platform's argument limit and produce nothing at all.
        bounded.filter { it !in untracked }.chunked(ARGV_CHUNK).forEach { chunk ->
            val part = git(*(listOf("diff", "--relative", "--no-ext-diff", "--no-textconv", "--no-color", base, "--") + chunk + CandidateSourceInputs.exclusions(root, folder?.prefix.orEmpty())).toTypedArray())
            if (part == null) notices += "Diff unavailable for ${chunk.size} tracked ${if (chunk.size == 1) "path" else "paths"}"
            else text.append(part)
        }
        bounded.filter { it in untracked }.forEach { name ->
            val addition = git("diff", "--no-index", "--no-ext-diff", "--no-textconv", "--no-color", "--", "/dev/null", name)
            if (addition == null) notices += "New-file diff unavailable: $name" else text.append(addition)
        }
        return ScopedDiff(text.toString(), notices)
    }

    /**
     * A fingerprint of every file git currently considers dirty, for telling one turn's work apart.
     *
     * [capture] answers "how does this tree differ from HEAD", which is the right question for a
     * candidate and the wrong one for a report: in a checkout carrying other uncommitted work it
     * names a hundred files the agent never touched, and the planner is told the agent changed them
     * all. Comparing two of these instead answers "what did *this* turn do".
     *
     * Only the dirty set is fingerprinted, because a file the agent edits necessarily becomes dirty:
     * a clean file it touches enters the set, a dirty file it edits changes digest, one it reverts
     * leaves. Fingerprinting the whole tree would also be correct, and far too slow to run twice a
     * cycle on a real repository.
     */
    fun dirtyManifest(): SourceManifest {
        val status = git(*(listOf("status", "--porcelain=v1", "-z", "--untracked-files=all", "--") + inputPaths).toTypedArray())
            ?: return SourceManifest(emptyMap(), available = false)
        // Porcelain v1 with -z emits "XY path" records separated by NUL; a rename or copy adds a
        // second record holding the original path, which is not itself a changed file.
        val records = status.split(NUL).filter { it.length > 3 }
        val scope = folder
        val paths = mutableListOf<String>()
        var index = 0
        while (index < records.size) {
            val record = records[index]
            val name = record.substring(3)
            if (scope == null) paths += name else scope.local(name)?.let(paths::add)
            if (record[0] == 'R' || record[0] == 'C') index++
            index++
        }
        val distinct = paths.distinct().sorted()
        val entries = distinct.take(MANIFEST_LIMIT).associateWith { name ->
            val file = File(root, name)
            when {
                Files.isSymbolicLink(file.toPath()) ->
                    "link:" + runCatching { Files.readSymbolicLink(file.toPath()).toString() }.getOrDefault("?")
                !file.exists() -> "absent"
                !file.isFile -> "directory"
                // Too big to hash twice a cycle; size and mtime still move when it is edited.
                file.length() > MANIFEST_FILE_LIMIT -> "large:" + file.length() + ":" + file.lastModified()
                else -> contentDigest(file.readBytes())
            }
        }
        return SourceManifest(entries, available = true, truncated = distinct.size > MANIFEST_LIMIT)
    }

    private fun contentDigest(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun git(vararg args: String): String? = runCatching {
        val process = ProcessBuilder(listOf("git", "--no-optional-locks", "-C", root.canonicalPath) + args)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val reader = java.util.concurrent.CompletableFuture.supplyAsync { process.inputStream.use { it.readNBytes(16_000_001) } }
        try {
            val bytes = reader.get(30, TimeUnit.SECONDS)
            if (bytes.size > 16_000_000) { process.destroyForcibly(); return@runCatching null }
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() !in if ("--no-index" in args) setOf(0, 1) else setOf(0)) null else bytes.decodeToString()
        } finally { if (process.isAlive) process.destroyForcibly() }
    }.getOrNull()
}

/** A diff narrowed to one turn's paths, honest about what narrowing it cost. */
data class ScopedDiff(val text: String, val notices: List<String>)

internal object CandidateSourceInputs {
    private val renders = listOf("png", "jpg", "jpeg", "webp", "xml", "json", "html", "txt", "properties", "zip", "mp4", "pdf")
    private val archiveName = Regex("[A-Za-z0-9._-]+")
    private val datedName = Regex("[0-9]{4}")

    fun hasExcludedAgentEvidence(root: File): Boolean =
        File(root, "records/.archive-paths").isFile || File(root, ".reaktor/exclude-agent-dir").exists()

    fun exclusions(root: File, prefix: String = ""): List<String> {
        val archive = File(root, "records/.archive-paths")
        val entries = if (archive.isFile && !Files.isSymbolicLink(archive.toPath())) {
            runCatching { archive.readLines() }.getOrDefault(emptyList())
        } else emptyList()
        fun archived(kind: String): List<String> = entries.mapNotNull { entry ->
            val name = entry.substringAfter("$kind:", "")
            if (entry.startsWith("$kind:") && archiveName.matches(name) && name != "." && name != "..") name else null
        }
        val datedReports = archived("report").filter(datedName::containsMatchIn).map { "records/$it" }
        val datedRenders = listOf("agent", "reports").map { "$it/*[0-9][0-9][0-9][0-9]*" } + datedReports
        val agentEvidence = (if (hasExcludedAgentEvidence(root)) listOf("agent") else emptyList()) + archived("agent").map { "records/$it" }
        val caches = listOf(".stash", ".gradle", ".kotlin", "node_modules", ".wrangler").flatMap {
            listOf("**/$it", "**/$it/**")
        }
        val excluded = caches + listOf(".claude/worktrees", ".claude/worktrees/**", ".reaktor/libexec", ".reaktor/libexec/**") +
            datedRenders.flatMap { folder -> renders.map { extension -> "$folder/**/*.$extension" } } +
            agentEvidence.flatMap { listOf(it, "$it/**") }
        return excluded.map { ":(top,exclude,glob)${if (prefix.isEmpty()) it else "$prefix/$it"}" }
    }
    fun paths(root: File, prefix: String = "") = listOf(if (prefix.isEmpty()) "." else ":(top)$prefix") + exclusions(root, prefix)
    fun scoped(top: File, scopes: List<String>) = scopes.flatMap { if (it.isEmpty()) paths(top) else paths(File(top, it), it) }
}

private const val MANIFEST_LIMIT = 5000
/** Above this a file is fingerprinted by size. Source files are far below it; binaries are not. */
private const val CONTENT_LIMIT = 1_000_000L
private const val SCOPE_LIMIT = 400
private const val ARGV_CHUNK = 100
private const val MANIFEST_FILE_LIMIT = 8_000_000L
private const val NUL = '\u0000'
