package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.reaktor.conductor.ArtifactRef
import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidate
import dev.shibasis.reaktor.conductor.workspace.board.AgentGraphSubject
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorktree
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorktreeReview
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorktreeRoot
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.store.LocalAgentArtifacts
import dev.shibasis.reaktor.conductor.workspace.target
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class AgentWorktreeInput(val task: String, val worktree: String, val candidate: String)
private fun AgentWorktreeRoot.prefix(): String = checkout?.let { path.removePrefix("$it/") }.orEmpty()
private fun AgentWorktreeRoot.top(): File = File(prefix().let { if (it.isEmpty()) source else source.removeSuffix("/$it") })
private val ClusterFolders = listOf("reaktor/reaktor-cluster", "reaktor/plane-machines/reaktor-cluster")

class AgentWorktrees(private val root: File, private val directory: Path, private val artifacts: LocalAgentArtifacts) {
    private class Repository(val top: File, val checkout: File, val baseline: String, val roots: List<AgentWorktreeRoot>) {
        val scopes: List<String> get() = roots.map { it.prefix() }
        fun local(entry: AgentWorktreeRoot, path: String): String? = entry.prefix().let { prefix ->
            if (prefix.isEmpty()) path else path.removePrefix("$prefix/").takeIf { path.startsWith("$prefix/") }
        }
        fun shared(entry: AgentWorktreeRoot, path: String): String = entry.prefix().let { if (it.isEmpty()) path else "$it/$path" }
    }
    private val cluster: File by lazy {
        GitFolder.of(root)?.takeIf { it.prefix.isNotEmpty() }?.top
            ?: root.canonicalFile.let { top -> if (ClusterFolders.any { File(top, it).isDirectory }) top else top.parentFile }
    }
    init { privateDirectory(directory) }
    private fun file(id: String): Path { require(id.matches(Regex("[a-f0-9]{64}"))); return directory.resolve("$id.json") }
    fun read(id: String): AgentWorktree = ConductorJson.decodeFromString(AgentWorktree.serializer(), Files.readString(file(id)))
    @Synchronized internal fun attach(id: String, runId: String): AgentWorktree {
        require(runId.isNotBlank() && runId.length <= 200)
        val value = read(id)
        if (runId == value.runId || runId in value.attemptRuns) return value
        require(value.attemptRuns.size < 100) { "Worktree attempt reference budget exhausted" }
        return value.copy(attemptRuns = value.attemptRuns + runId).also { save(it); register(it) }
    }
    internal fun capture(id: String, subjects: List<AgentGraphSubject> = emptyList()): AgentCandidate {
        val value = read(id)
        val location = directory.resolve(id).toRealPath()
        val roots = value.roots.map { entry ->
            File(entry.path).canonicalFile.also { path ->
                val checkout = File(entry.checkout ?: entry.path).canonicalFile
                require(checkout.toPath().parent == location && File(checkout, ".git").isFile && path.toPath().startsWith(checkout.toPath())) {
                    "Worktree source is no longer owned"
                }
            }
        }
        val workingRoot = File(value.roots.single { it.source == root.canonicalPath }.path)
        return SourceCandidates(workingRoot, artifacts, roots).capture(subjects)
    }
    private fun save(value: AgentWorktree) = atomicWrite(file(value.id), ConductorJson.encodeToString(AgentWorktree.serializer(), value))
    private fun registration(id: String): Path? {
        val state = cluster.toPath().resolve(".remote-dev")
        return if (Files.isRegularFile(state.resolve("config.json")))
            state.resolve("worktrees").resolve("${digest(root.canonicalPath + ":" + id)}.json") else null
    }
    private fun register(value: AgentWorktree) {
        val target = registration(value.id) ?: return
        val config = ConductorJson.parseToJsonElement(Files.readString(target.parent.parent.resolve("config.json"))).jsonObject
        val projects = config.getValue("projects").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val owners = value.roots.map { File(it.source).canonicalFile }.filter { it.name in projects }
        val allow = config["source_roots"]?.jsonObject.orEmpty()
        val siblings = owners.flatMap { owner ->
            val configured = allow[owner.name]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet()
            ExternalFolders(owner).externalSourceRoots().filter { configured == null || it.name in configured }
        }.toSet()
        require(value.roots.all {
            val source = File(it.source).canonicalFile
            source.parentFile == cluster && (source.name in projects || source in siblings)
        }) {
            "Worktree sources must belong to the configured build workspace"
        }
        privateDirectory(target.parent)
        atomicWrite(target, ConductorJson.encodeToString(AgentWorktree.serializer(), value))
    }
    @Synchronized fun remove(id: String) {
        val value = read(id)
        value.roots.map { File(it.checkout ?: it.path).canonicalFile.toPath() }.distinct().forEach { path ->
            require(path.parent == directory.resolve(id).toRealPath())
            if (Files.exists(path)) git(path.toFile(), listOf("worktree", "remove") +
                (if (value.applyState in listOf("applied", "abandoned")) listOf("--force") else emptyList()) + path.toString())
        }
        registration(id)?.let(Files::deleteIfExists)
        directory.resolve(id).toFile().deleteTreeSafely(within = directory.toFile())
        Files.delete(file(id))
    }
    @Synchronized internal fun retainSnapshot(id: String): ArtifactRef {
        val value = read(id)
        val before = capture(id)
        require(before.complete) { "Snapshot coverage is incomplete; keep the checkout" }
        val ref = "refs/reaktor/abandoned/$id/${before.id}"
        val commits = repositories(value).associateWith { repository ->
            val tree = snapshot(repository.checkout, repository.scopes)
            git(repository.checkout, listOf("-c", "user.name=Reaktor", "-c", "user.email=agents@localhost",
                "commit-tree", tree, "-p", repository.baseline, "-m", "Reaktor abandoned work snapshot")).trim()
        }
        val after = capture(id)
        require(after.complete && before.id == after.id) { "Source changed during snapshot; keep the checkout" }
        commits.forEach { (repository, commit) ->
            git(repository.checkout, listOf("update-ref", ref, commit))
            require(git(repository.checkout, listOf("rev-parse", ref)).trim() == commit) { "Snapshot reference was not retained" }
        }
        return artifacts.put(buildJsonObject {
            put("worktree", id); put("candidate", before.id)
            put("restore", "For each root: git -C <source> worktree add --detach <new-path> <ref>")
            putJsonArray("roots") { commits.forEach { (repository, commit) -> repository.roots.forEach { entry -> add(buildJsonObject {
                put("source", entry.source); put("ref", ref); put("commit", commit); put("baseline", entry.baseline)
            }) } } }
        }.toString(), "worktree-snapshot")
    }

    @Synchronized internal fun abandon(id: String, snapshot: ArtifactRef) {
        val manifest = ConductorJson.parseToJsonElement(artifacts.text(snapshot)).jsonObject
        require(snapshot.kind == "worktree-snapshot" && manifest.getValue("worktree").jsonPrimitive.content == id)
        val value = read(id)
        val roots = manifest.getValue("roots").jsonArray
        require(roots.size == value.roots.size && roots.map { it.jsonObject.getValue("source").jsonPrimitive.content }.toSet() == value.roots.map { it.source }.toSet()) { "Snapshot must retain every owned root" }
        roots.forEach { item ->
            val entry = item.jsonObject
            val source = entry.getValue("source").jsonPrimitive.content
            val owned = value.roots.firstOrNull { it.source == source }
            require(owned != null)
            require(git(File(owned.checkout ?: owned.path), listOf("rev-parse", entry.getValue("ref").jsonPrimitive.content)).trim() ==
                entry.getValue("commit").jsonPrimitive.content) { "Retained snapshot changed; keep the checkout" }
        }
        val current = capture(id)
        require(current.complete && current.id == manifest.getValue("candidate").jsonPrimitive.content) { "Source changed after snapshot; keep the checkout" }
        save(value.copy(applyState = "abandoned"))
        remove(id)
    }

    fun prepare(runId: String, participant: String): AgentWorktree =
        prepare(runId, participant) { SourceCandidates(root, artifacts).capture() }

    @Synchronized internal fun prepare(runId: String, participant: String, capture: () -> AgentCandidate): AgentWorktree {
        val id = digest("$runId:$participant")
        if (Files.exists(file(id))) return read(id).also(::register)
        repeat(3) { attempt ->
            val source = capture()
            if (!source.complete && source.moving() && attempt < 2) return@repeat
            require(source.baseCommit != null) { "Worktree isolation needs a Git baseline" }
            require(source.complete) { "Worktree baseline coverage is incomplete: ${source.notices.joinToString()}" }
            require(source.sourceRoots.size <= 16)
            val sources = source.sourceRoots.map { File(it).canonicalFile }
            require(sources.all { it.parentFile == root.canonicalFile.parentFile }) { "Isolation currently requires sibling source repositories; inspect the source-root graph" }
            require(sources.map { it.name }.distinct().size == sources.size)
            val location = directory.resolve(id).also(::privateDirectory)
            val roots = mutableListOf<AgentWorktreeRoot>()
            try {
                grouped(sources).forEach { (top, members) ->
                    val tree = snapshot(top, members.map { it.second })
                    val head = git(top, listOf("rev-parse", "HEAD")).trim()
                    val commit = git(top, listOf("-c", "user.name=Reaktor", "-c", "user.email=agents@localhost", "commit-tree", tree, "-p", head, "-m", "Reaktor isolated source baseline")).trim()
                    val path = location.resolve(top.name)
                    require(!Files.exists(path)) { "An unfinished worktree needs inspection: $path" }
                    roots += owned(members, path, commit)
                    checkout(top, path, commit, members.map { it.second })
                }
                val current = capture()
                if (!current.complete || current.sourceDigest != source.sourceDigest) {
                    discard(roots, location)
                    require(current.complete || current.moving()) { "Worktree baseline coverage is incomplete: ${current.notices.joinToString()}" }
                    check(attempt < 2) { "Source moved during all three isolation attempts; retry after the source settles" }
                    return@repeat
                }
                return AgentWorktree(id, runId, participant, source.sourceDigest, roots).also { save(it); register(it) }
            } catch (failure: Exception) {
                runCatching {
                    discard(roots, location)
                    Files.deleteIfExists(file(id))
                    registration(id)?.let(Files::deleteIfExists)
                }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
        error("Source did not settle for worktree isolation")
    }

    @Synchronized internal fun freeze(graph: String): Map<String, String> {
        repeat(3) { attempt ->
            val before = SourceCandidates(root, artifacts).capture()
            require(before.complete) { "Graph baseline coverage is incomplete" }
            val sources = before.sourceRoots.map { File(it).canonicalFile }
            require(sources.size in 1..16 && sources.all { it.parentFile == root.canonicalFile.parentFile })
            val commits = grouped(sources).map { (top, members) ->
                Triple(top, members, commit(top, snapshot(top, members.map { it.second }), listOf(git(top, listOf("rev-parse", "HEAD")).trim()), "Reaktor graph baseline"))
            }
            val after = SourceCandidates(root, artifacts).capture()
            if (!after.complete || before.id != after.id) {
                check(attempt < 2) { "Source moved while freezing the graph baseline" }
                return@repeat
            }
            commits.forEach { (top, _, commit) -> git(top, listOf("update-ref", "refs/reaktor/graphs/" + digest(graph + ":" + root.canonicalPath), commit)) }
            return commits.flatMap { (_, members, commit) -> members.map { it.first.path to commit } }.toMap()
        }
        error("Source did not settle for the graph baseline")
    }

    @Synchronized internal fun prepareFrom(runId: String, participant: String, base: Map<String, String>, inputs: List<AgentWorktreeInput>, keepConflicts: Boolean = false): AgentWorktree {
        require(base.size in 1..16 && root.canonicalPath in base)
        require(base.all { (source, commit) -> File(source).canonicalPath == source &&
            File(source).parentFile == root.canonicalFile.parentFile && commit.matches(Regex("[a-f0-9]{40,64}")) })
        require(inputs.size <= 100 && inputs.map { it.task }.distinct().size == inputs.size)
        val ordered = inputs.sortedWith(compareBy({ it.task.removePrefix("T").toIntOrNull() ?: Int.MAX_VALUE }, { it.task }))
        val manifest = ordered.associate { it.task to it.candidate }
        val id = digest("$runId:$participant")
        if (Files.exists(file(id))) return read(id).also { value ->
            require(value.inputs == manifest && value.roots.associate { it.source to it.baseline } == base) { "Prepared inputs changed; start a fresh attempt" }
            ordered.forEach(::validateInput)
            register(value)
        }
        val groups = grouped(base.keys.map(::File))
        val baselines = groups.associate { (top, members) ->
            require(members.map { base.getValue(it.first.path) }.distinct().size == 1) { "Sources in one repository need one graph baseline" }
            top.path to base.getValue(members.first().first.path)
        }
        val commits = ordered.associateWith { input ->
            val value = validateInput(input)
            require(value.roots.associate { it.source to it.baseline } == base) { "Input ${input.task} uses another graph baseline" }
            val trees = repositories(value).associate { repository -> repository.top.path to snapshot(repository.checkout, repository.scopes) }
            validateInput(input)
            trees.mapValues { (top, tree) ->
                val repository = File(top)
                val ref = "refs/reaktor/candidates/${input.candidate}"
                val retained = runCatching { git(repository, listOf("rev-parse", "--verify", "--quiet", ref)).trim() }.getOrNull()
                if (retained != null) {
                    require(git(repository, listOf("rev-parse", "$retained^{tree}")).trim() == tree) { "Retained candidate changed" }
                    retained
                } else {
                    val parents = (listOf(baselines.getValue(top)) + value.inputs.values.map { candidate ->
                        git(repository, listOf("rev-parse", "--verify", "refs/reaktor/candidates/$candidate")).trim()
                    }).distinct()
                    commit(repository, tree, parents, "Reaktor candidate ${input.candidate}").also {
                        git(repository, listOf("update-ref", ref, it, ""))
                    }
                }
            }
        }
        val conflicts = linkedSetOf<String>()
        val trees = groups.associate { (repository, _) ->
            var combined = baselines.getValue(repository.path)
            ordered.forEach { input ->
                val next = commits.getValue(input).getValue(repository.path)
                val merged = try { git(repository, listOf("merge-tree", "--write-tree", "--name-only", "-z", combined, next)) }
                    catch (failure: GitFailure) {
                        if (!keepConflicts || failure.status != 1) error("Candidate integration conflict at ${input.task}: ${failure.message}")
                        val paths = failure.output.split('\u0000').drop(1).takeWhile { it.isNotEmpty() }
                        require(paths.isNotEmpty() && paths.size <= 200 && paths.all { path ->
                            path.length <= 4000 && !File(path).isAbsolute && path.split('/').none { it == ".." }
                        }) { "Git returned no bounded conflicting paths" }
                        conflicts += paths.map { path -> File(repository, path).relativeTo(root).invariantSeparatorsPath }
                        require(conflicts.size <= 200) { "Integration has more than 200 conflicting paths" }
                        failure.output
                    }
                val tree = merged.substringBefore('\u0000').substringBefore('\n').trim()
                require(tree.matches(Regex("[a-f0-9]{40,64}"))) { "Git returned no integrated tree" }
                combined = commit(repository, tree, listOf(combined, next).distinct(), "Reaktor integrated inputs")
            }
            repository.path to git(repository, listOf("rev-parse", "$combined^{tree}")).trim()
        }
        val location = directory.resolve(id).also(::privateDirectory)
        val roots = mutableListOf<AgentWorktreeRoot>()
        try {
            groups.forEach { (repository, members) ->
                val baseline = baselines.getValue(repository.path)
                val path = location.resolve(repository.name)
                require(!Files.exists(path)) { "An unfinished worktree needs inspection: $path" }
                roots += owned(members, path, baseline)
                checkout(repository, path, baseline, members.map { it.second })
                val patch = git(repository, listOf("diff", "--binary", "--no-renames", "--no-ext-diff", "--no-textconv", baseline, trees.getValue(repository.path)))
                if (patch.isNotBlank()) apply(path.toFile(), patch, check = false)
            }
            ordered.forEach(::validateInput)
            return AgentWorktree(id, runId, participant, digest(base.toSortedMap().entries.joinToString()), roots, inputs = manifest, conflicts = conflicts.toList()).also { save(it); register(it) }
        } catch (failure: Exception) {
            runCatching {
                discard(roots, location)
                Files.deleteIfExists(file(id))
                registration(id)?.let(Files::deleteIfExists)
            }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    internal fun requireResolved(id: String) {
        val value = read(id)
        val working = File(value.roots.single { it.source == root.canonicalPath }.path)
        value.conflicts.forEach { path ->
            val file = File(working, path).canonicalFile
            require(value.roots.any { file.toPath().startsWith(File(it.path).canonicalFile.toPath()) }) { "Conflict path left its owned roots" }
            require(!file.isFile || !file.useLines { lines -> lines.any { it.startsWith("<<<<<<< ") || it.startsWith(">>>>>>> ") } }) {
                "Unresolved integration conflict: $path"
            }
        }
    }

    private fun validateInput(input: AgentWorktreeInput): AgentWorktree {
        val current = capture(input.worktree)
        require(current.complete && current.id == input.candidate) { "Input ${input.task} candidate is stale or incomplete" }
        return read(input.worktree)
    }

    private fun commit(source: File, tree: String, parents: List<String>, message: String): String =
        git(source, listOf("-c", "user.name=Reaktor", "-c", "user.email=agents@localhost", "commit-tree", tree) +
            parents.flatMap { listOf("-p", it) } + listOf("-m", message)).trim()

    private fun AgentCandidate.moving() = notices.isNotEmpty() && notices.all {
        "Source changed during capture:" in it || "Source grew beyond capture budget:" in it || it == "Included source coverage is incomplete"
    }

    private fun discard(roots: List<AgentWorktreeRoot>, location: Path) {
        roots.map { File(it.checkout ?: it.path).toPath() }.distinct().asReversed().forEach { path ->
            require(path.parent == location && location.parent == directory)
            if (Files.exists(path)) {
                if (Files.exists(path.resolve(".git"))) git(path.toFile(), listOf("worktree", "remove", "--force", path.toString()))
                else path.toFile().deleteTreeSafely(within = location.toFile())
            }
        }
        Files.deleteIfExists(location)
    }
    private fun grouped(sources: List<File>): List<Pair<File, List<Pair<File, String>>>> = sources.map { it to GitFolder.of(it) }
        .groupBy({ (source, folder) -> folder?.top ?: source }, { (source, folder) -> source to folder?.prefix.orEmpty() }).toList()
    private fun owned(members: List<Pair<File, String>>, path: Path, commit: String) = members.map { (member, prefix) ->
        if (prefix.isEmpty()) AgentWorktreeRoot(member.path, path.toString(), commit) else AgentWorktreeRoot(member.path, path.resolve(prefix).toString(), commit, path.toString())
    }
    private fun checkout(source: File, path: Path, commit: String, scopes: List<String>) {
        val sparse = if (scopes == listOf("")) listOf("/*", "!/agent/").takeIf { CandidateSourceInputs.hasExcludedAgentEvidence(source) }
        else {
            val inputs = scopes.flatMap { scope ->
                ExternalFolders(source.resolve(scope)).externalDirectories()
            }.map { it.relativeTo(source).invariantSeparatorsPath }
            listOf("/*", "!/*/") + (scopes + inputs).distinct().flatMap { scope ->
                listOf("/$scope/") + if (CandidateSourceInputs.hasExcludedAgentEvidence(source.resolve(scope))) listOf("!/$scope/agent/") else emptyList()
            }
        }
        git(source, listOf("worktree", "add") + (if (sparse != null) listOf("--no-checkout") else emptyList()) + listOf("--detach", path.toString(), commit))
        if (sparse != null) {
            git(path.toFile(), listOf("sparse-checkout", "set", "--no-cone", "--") + sparse)
            git(path.toFile(), listOf("read-tree", "-mu", "HEAD"))
        }
    }
    private fun repositories(worktree: AgentWorktree): List<Repository> = worktree.roots.groupBy { it.checkout ?: it.path }.map { (checkout, roots) ->
        Repository(roots.first().top(), File(checkout), roots.first().baseline, roots)
    }
    private fun requireLive(repository: Repository) = require(GitFolder.of(repository.top)?.top == repository.top.canonicalFile) {
        "${repository.top.path} is no longer the top of its own git repository, so this worktree was made in another layout; land it from ${repository.checkout.path} by hand or start the task again"
    }
    fun list(runId: String): List<AgentWorktree> = Files.list(directory).use { files -> files
        .filter { it.fileName.toString().matches(Regex("[a-f0-9]{64}\\.json")) }.toList()
        .map { read(it.fileName.toString().removeSuffix(".json")) }.filter { it.runId == runId || runId in it.attemptRuns } }

    @Synchronized fun review(id: String): AgentWorktreeReview {
        val worktree = read(id)
        repositories(worktree).forEach(::requireLive)
        val patches = patches(worktree)
        val files = changed(worktree)
        val conflicts = mutableListOf<String>()
        val source = repositories(worktree).joinToString("\n") { repository ->
            val paths = repository.roots.flatMap { entry -> files.getValue(entry).map { repository.shared(entry, it) } }
            val current = snapshot(repository.top, repository.scopes)
            val moved = if (paths.isEmpty()) "" else git(repository.top,
                listOf("diff", "--binary", "--no-ext-diff", "--no-textconv", repository.baseline, current, "--") + paths)
            if (moved.isNotBlank()) conflicts += "${repository.top.name}: candidate files changed since the baseline: ${paths.joinToString()}"
            "${repository.top.path}:${repository.baseline}:$paths\n$moved"
        }
        patches.forEach { (repository, patch) -> if (patch.isNotBlank()) runCatching { apply(repository.top, patch, check = true) }
            .onFailure { conflicts += "${repository.top.name}: ${it.message.orEmpty().take(1000)}" } }
        val combined = patches.entries.joinToString("\n") { (repository, patch) -> "# ${repository.top.path}\n$patch" }
        require(combined.toByteArray().size <= 16_000_000) { "Worktree review exceeds 16 MB" }
        val changed = files.flatMap { (entry, paths) -> paths.map { "${File(entry.source).name}/$it" } }
        return AgentWorktreeReview(worktree, digest(combined), digest(source), changed, combined.take(60000), conflicts)
    }

    private fun changed(worktree: AgentWorktree): Map<AgentWorktreeRoot, List<String>> = repositories(worktree).flatMap { repository ->
        val paths = git(repository.checkout, listOf("diff", "--no-renames", "--name-only", "-z", repository.baseline, snapshot(repository.checkout, repository.scopes)))
            .split('\u0000').filter(String::isNotBlank)
        repository.roots.map { entry -> entry to paths.mapNotNull { repository.local(entry, it) } }
    }.toMap()

    internal fun files(id: String): List<File> = changed(read(id)).flatMap { (entry, paths) ->
        paths.map { File(entry.source, it).canonicalFile }
    }

    @Synchronized internal fun land(id: String, expectedPatch: String, expectedSource: String, message: String): Map<String, String> {
        val worktree = read(id)
        require(worktree.applyState == null) { "A previous apply needs reconciliation before landing" }
        val review = review(id)
        require(review.patchDigest == expectedPatch && review.sourceRevision == expectedSource) { "Review is stale" }
        require(review.conflicts.isEmpty()) { review.conflicts.joinToString("\n") }
        val patches = patches(worktree).filterValues(String::isNotBlank)
        require(patches.isNotEmpty()) { "The candidate has no changes to land" }
        require(digest(patches(worktree).entries.joinToString("\n") { (repository, patch) -> "# ${repository.top.path}\n$patch" }) == expectedPatch) { "Worktree changed during landing" }
        val files = changed(worktree)
        data class Prepared(val repository: Repository, val head: String, val branch: String, val commit: String,
            val index: Path, val replacement: Path)
        val locks = mutableListOf<Path>()
        val temporary = mutableListOf<Path>()
        var applied = false
        try {
            val prepared = patches.map { (repository, patch) ->
                val source = repository.top
                val paths = repository.roots.flatMap { entry -> files.getValue(entry).map { repository.shared(entry, it) } }
                val index = Path.of(git(source, listOf("rev-parse", "--path-format=absolute", "--git-path", "index")).trim())
                require(!Files.isSymbolicLink(index)) { "Git index is a symbolic link" }
                val lock = Path.of("$index.lock")
                Files.createFile(lock)
                locks.add(lock)
                require(git(source, listOf("diff", "--cached", "--name-only", "-z", "--") + paths).isEmpty()) {
                    "Staged changes in candidate files: ${source.path}: ${paths.joinToString()}"
                }
                val head = git(source, listOf("rev-parse", "HEAD")).trim()
                val branch = git(source, listOf("symbolic-ref", "HEAD")).trim()
                val selected = Files.createTempFile("reaktor-land-", ".index").also(temporary::add)
                Files.delete(selected)
                val env = mapOf("GIT_INDEX_FILE" to selected.toString())
                git(source, listOf("read-tree", head), env)
                runCatching { apply(source, patch, check = false, environment = env, cached = true) }.getOrElse {
                    error("Candidate patch depends on uncommitted source in ${source.path}: ${paths.joinToString()}: ${it.message}")
                }
                val tree = git(source, listOf("write-tree"), env).trim()
                val commit = git(source, listOf("-c", "user.name=Reaktor", "-c", "user.email=agents@localhost",
                    "commit-tree", tree, "-p", head, "-m", message)).trim()
                val replacement = Files.createTempFile(index.parent, "reaktor-land-", ".index").also(temporary::add)
                if (Files.exists(index)) Files.copy(index, replacement, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                else {
                    Files.delete(replacement)
                    git(source, listOf("read-tree", head), mapOf("GIT_INDEX_FILE" to replacement.toString()))
                }
                val actual = mapOf("GIT_INDEX_FILE" to replacement.toString())
                paths.forEach { path ->
                    val item = git(source, listOf("ls-tree", "-z", commit, "--", path)).removeSuffix("\u0000")
                    if (item.isEmpty()) git(source, listOf("update-index", "--force-remove", "--", path), actual)
                    else {
                        val parts = item.substringBefore('\t').split(' ')
                        require(parts.size == 3 && parts[1] == "blob") { "Unsupported candidate index entry: $path" }
                        git(source, listOf("update-index", "--add", "--cacheinfo", parts[0], parts[2], path), actual)
                    }
                }
                Prepared(repository, head, branch, commit, index, replacement)
            }
            prepared.forEach {
                require(git(it.repository.top, listOf("rev-parse", "HEAD")).trim() == it.head &&
                    git(it.repository.top, listOf("symbolic-ref", "HEAD")).trim() == it.branch) { "HEAD moved before landing" }
            }
            apply(id, expectedPatch, expectedSource)
            applied = true
            prepared.forEach {
                val source = it.repository.top
                require(git(source, listOf("symbolic-ref", "HEAD")).trim() == it.branch) { "Branch changed during landing" }
                git(source, listOf("update-ref", "-m", message, it.branch, it.commit, it.head))
                Files.move(it.replacement, it.index, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            return prepared.flatMap { landed -> landed.repository.roots.filter { files.getValue(it).isNotEmpty() }.map { File(it.source).name to landed.commit } }.toMap()
        } catch (failure: Exception) {
            if (applied) save(read(id).copy(applyState = "needs-reconciliation"))
            throw failure
        } finally {
            temporary.forEach(Files::deleteIfExists)
            locks.asReversed().forEach(Files::deleteIfExists)
        }
    }

    @Synchronized fun apply(id: String, expectedPatch: String, expectedSource: String): AgentWorktreeReview {
        val prior = read(id)
        if (prior.appliedPatch == expectedPatch && prior.applyState == "applied") return review(id)
        require(prior.applyState == null) { "A previous apply needs reconciliation; inspect the source and retained worktree" }
        val review = review(id)
        require(review.patchDigest == expectedPatch && review.sourceRevision == expectedSource) { "Review is stale; inspect the current patch and source" }
        require(review.conflicts.isEmpty()) { review.conflicts.joinToString("\n") }
        val patches = patches(prior)
        require(digest(patches.entries.joinToString("\n") { (repository, patch) -> "# ${repository.top.path}\n$patch" }) == expectedPatch) { "Worktree changed during review" }
        save(prior.copy(applyState = "applying", appliedPatch = expectedPatch))
        try {
            patches.forEach { (repository, patch) -> if (patch.isNotBlank()) apply(repository.top, patch, check = false) }
            save(prior.copy(applyState = "applied", appliedPatch = expectedPatch))
        } catch (failure: Exception) {
            save(prior.copy(applyState = "needs-reconciliation", appliedPatch = expectedPatch))
            throw IllegalStateException("Apply may have changed some roots; inspect before retrying. ${failure.message}", failure)
        }
        return review(id)
    }

    private fun patches(worktree: AgentWorktree): Map<Repository, String> = repositories(worktree).associateWith { repository ->
        require(repository.checkout.canonicalFile.toPath().startsWith(directory.toRealPath()))
        git(repository.checkout, listOf("diff", "--binary", "--no-renames", "--no-ext-diff", "--no-textconv", repository.baseline, snapshot(repository.checkout, repository.scopes)))
    }
    private fun snapshot(directory: File, scopes: List<String> = listOf("")): String {
        val index = Files.createTempFile("reaktor-index-", ".tmp")
        Files.delete(index)
        return try {
            val env = mapOf("GIT_INDEX_FILE" to index.toString())
            git(directory, listOf("read-tree", "HEAD"), env)
            git(directory, listOf("add", "-A", "--") + CandidateSourceInputs.scoped(directory, scopes), env)
            git(directory, listOf("write-tree"), env).trim()
        } finally { Files.deleteIfExists(index) }
    }
    private fun apply(root: File, patch: String, check: Boolean, environment: Map<String, String> = emptyMap(), cached: Boolean = false) {
        val file = Files.createTempFile("reaktor-apply-", ".patch")
        try { Files.writeString(file, patch); git(root, listOf("apply", "--binary", "--whitespace=nowarn") +
            (if (check) listOf("--check") else emptyList()) + (if (cached) listOf("--cached") else emptyList()) + listOf("--", file.toString()), environment) }
        finally { Files.deleteIfExists(file) }
    }
    private class GitFailure(val status: Int, val output: String) : IllegalStateException(output.take(2000))

    private fun git(root: File, args: List<String>, environment: Map<String, String> = emptyMap()): String {
        val output = Files.createTempFile("reaktor-git-", ".log")
        try {
            val process = ProcessBuilder(listOf("git", "-C", root.path) + args).apply { environment().putAll(environment) }
                .redirectErrorStream(true).redirectOutput(output.toFile()).start()
            if (!process.waitFor(60, TimeUnit.SECONDS)) { process.destroyForcibly(); error("Git timed out") }
            require(Files.size(output) <= 16_000_000) { "Git output exceeds 16 MB" }
            val text = Files.readString(output)
            if (process.exitValue() != 0) throw GitFailure(process.exitValue(), text)
            return text
        } finally { Files.deleteIfExists(output) }
    }
}
