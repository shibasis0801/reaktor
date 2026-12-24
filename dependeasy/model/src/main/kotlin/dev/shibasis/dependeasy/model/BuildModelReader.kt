package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.deploy.InfrastructureShip
import dev.shibasis.dependeasy.model.deploy.ServerRolloutKernel
import dev.shibasis.dependeasy.model.jvm.JvmEntry
import dev.shibasis.dependeasy.model.migrations.MigrationKernel
import dev.shibasis.dependeasy.model.specs.BuildDeclarationInputs
import dev.shibasis.dependeasy.model.workers.WorkerSecretsKernel
import dev.shibasis.dependeasy.model.workspace.GradlePlan
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.model.workspace.GradleRequest
import dev.shibasis.dependeasy.model.workspace.GradleRunResult
import dev.shibasis.dependeasy.model.workspace.PlannedGradleTask
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.invariantSeparatorsPathString

object BuildModelReader {
    const val RelativePath = "build/dependeasy/model.json"
    const val MaxBytes = 16 * 1024 * 1024
    private const val MaxAuxiliaryBytes = 8 * 1024 * 1024
    private const val MaxCachedModels = 8
    private const val RacyCleanWindowMillis = 2_000L
    val json = Json { encodeDefaults = true }

    private data class CachedModel(
        val size: Long,
        val modifiedNanos: Long,
        val fileKey: String?,
        val sha256: String,
        val modelRef: SoftReference<BuildModel>,
    )

    private val modelCacheLock = Any()
    private val modelCache = object : LinkedHashMap<String, CachedModel>(MaxCachedModels + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedModel>?): Boolean = size > MaxCachedModels
    }

    fun workspaceRoot(product: File): File = ExternalFolders(product).compositeRoot() ?: product

    fun decode(text: String): BuildModel {
        require(text.toByteArray(Charsets.UTF_8).size <= MaxBytes) { "Build model exceeds $MaxBytes bytes" }
        val document = json.parseToJsonElement(text).jsonObject
        val schema = document["schema"]?.jsonPrimitive?.intOrNull
        require(schema == 4) { "Unsupported build model schema $schema; exportBuildModel must be rerun" }
        val model = json.decodeFromJsonElement<BuildModel>(document)
        require(model.builds.map { it.name }.distinct().size == model.builds.size) { "Duplicate build identity" }
        require(model.nodes.map { it.id }.distinct().size == model.nodes.size) { "Duplicate build node identity" }
        val builds = model.builds.map { it.name }.toSet()
        require(model.nodes.all { it.id.build in builds }) { "Unknown node build" }
        require(model.declarations.all { it.build in builds }) { "Unknown declaration build" }
        require(model.declarations.all { (it.kind == DeclarationInputKind.Option) == (it.option != null) }) { "Option declaration needs its recorded evidence" }
        return model
    }

    fun read(root: File): BuildModel {
        val model = declaredModel(root)
        val stale = changedDeclarations(root, model)
        require(stale.isEmpty()) { "Build model is stale: ${stale.size} declaration inputs changed; rerun exportBuildModel" }
        return model
    }

    fun readAllowingStale(root: File): BuildModel = declaredModel(root)

    private fun declaredModel(root: File): BuildModel {
        val canonicalRoot = root.canonicalFile
        val file = canonicalRoot.resolve(RelativePath)
        require(file.isFile) { "No build model yet. Run ./gradlew exportBuildModel in ${root.path}" }
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        val size = attrs.size()
        require(size <= MaxBytes) { "Build model exceeds $MaxBytes bytes" }
        val modifiedNanos = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)
        val fileKey = attrs.fileKey()?.toString()
        val cacheKey = "${canonicalRoot.path}\u0000${file.canonicalPath}"
        val cached = synchronized(modelCacheLock) { modelCache[cacheKey] }
        val cachedModel = cached?.modelRef?.get()
        if (cached != null && cachedModel != null &&
            cached.size == size && cached.modifiedNanos == modifiedNanos && cached.fileKey == fileKey &&
            System.currentTimeMillis() - attrs.lastModifiedTime().toMillis() > RacyCleanWindowMillis
        ) {
            return cachedModel
        }
        val bytes = file.inputStream().use { it.readNBytes(MaxBytes + 1) }
        require(bytes.size <= MaxBytes) { "Build model exceeds $MaxBytes bytes" }
        val sha256 = digestBytes(bytes)
        if (cached != null && cachedModel != null && cached.sha256 == sha256) {
            synchronized(modelCacheLock) {
                modelCache[cacheKey] = CachedModel(size, modifiedNanos, fileKey, sha256, SoftReference(cachedModel))
            }
            return cachedModel
        }
        val model = decode(bytes.toString(Charsets.UTF_8))
        val directories = model.builds.associate { it.name to canonicalRoot.resolve(it.directory).canonicalFile }
        model.declarations.filter { it.kind != DeclarationInputKind.Option }.forEach { input ->
            val owner = directories.getValue(input.build)
            require(owner.resolve(input.path).canonicalFile.toPath().startsWith(owner.toPath())) { "Declaration escapes its build" }
        }
        synchronized(modelCacheLock) {
            modelCache[cacheKey] = CachedModel(size, modifiedNanos, fileKey, sha256, SoftReference(model))
        }
        return model
    }

    private fun digestBytes(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    fun changedDeclarations(root: File, model: BuildModel): List<DeclarationInput> {
        val directories = model.builds.associate { it.name to root.resolve(it.directory).canonicalFile }
        return model.declarations.filter { it.kind != DeclarationInputKind.Option }.filter { input ->
            val owner = directories.getValue(input.build)
            val declaration = owner.resolve(input.path).canonicalFile
            require(declaration.toPath().startsWith(owner.toPath())) { "Declaration escapes its build" }
            when (input.kind) {
                DeclarationInputKind.File -> !declaration.isFile || digest(declaration) != input.sha256
                DeclarationInputKind.Membership -> BuildDeclarationInputs.membership(declaration) != input.sha256
                DeclarationInputKind.Option -> false
            }
        }
    }


    fun affected(root: File, since: String, view: String = "nodes", offset: Int = 0, limit: Int = 10): JsonObject {
        require(offset >= 0 && limit in 1..10)
        require(view in setOf("nodes", "changes", "omissions", "revisions")) { "Expected nodes, changes, omissions or revisions" }
        val inventory = affectedInputs(root, since)
        val rows = inventory.getValue(view).jsonArray
        return buildJsonObject {
            (inventory - setOf("nodes", "changes", "omissions", "revisions")).forEach { (key, value) -> put(key, value) }
            put("view", view); put("offset", offset); put("total", rows.size)
            put(view, JsonArray(rows.drop(offset).take(limit)))
            if (offset + limit < rows.size) put("nextOffset", offset + limit)
        }
    }

    fun affectedInputs(root: File, since: String): JsonObject {
        require(since.isNotBlank() && !since.startsWith('-') && since.none(Char::isISOControl)) { "Expected one Git commit reference" }
        val model = declaredModel(root)
        val directories = model.builds.associate { it.name to root.resolve(it.directory).canonicalFile }
        val omissions = model.omissions.map { json.encodeToJsonElement(it).jsonObject }.toMutableList()
        fun omission(node: NodeId?, reason: String, reference: String) {
            omissions += buildJsonObject { node?.let { put("node", it.toString()) }; put("reason", reason); put("reference", reference) }
        }
        val revisions = mutableListOf<JsonObject>()
        val changes = linkedMapOf<Pair<String, String>, java.nio.file.Path>()
        val repositories = linkedMapOf<File, MutableList<Pair<String, File>>>()
        for ((build, directory) in directories) {
            val repository = runCatching { File(affectedGit(directory, listOf("rev-parse", "--show-toplevel")).trim()).canonicalFile }.getOrNull()
            when {
                repository == null -> omission(null, "Declared build has no readable Git repository", build)
                repository != directory && affectedIgnored(repository, directory.relativeTo(repository).invariantSeparatorsPath) ->
                    omission(null, "Declared build folder is ignored by its Git repository", build)
                else -> repositories.getOrPut(repository) { mutableListOf() } += build to directory
            }
        }
        for ((repository, builds) in repositories) {
            val base = affectedGit(repository, listOf("rev-parse", "--verify", "--end-of-options", "$since^{commit}")).trim()
            require(base.matches(Regex("[0-9a-f]{40,64}"))) { "Git reference did not resolve to one commit in ${builds.joinToString { it.first }}" }
            val head = affectedGit(repository, listOf("rev-parse", "HEAD")).trim()
            for ((build, _) in builds) revisions += buildJsonObject { put("build", build); put("since", base); put("head", head) }
            val scope = if (builds.any { it.second == repository }) emptyList<String>()
                else builds.map { ":(literal)" + it.second.relativeTo(repository).invariantSeparatorsPath }.distinct()
            val names = affectedGit(repository, listOf("diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only", "-z", base, "--") + scope) +
                affectedGit(repository, listOf("ls-files", "--others", "--exclude-standard", "-z", "--") + scope)
            val deepest = builds.sortedByDescending { it.second.toPath().nameCount }
            for (name in names.split('\u0000').filter(String::isNotEmpty).distinct().sorted()) {
                val path = repository.toPath().resolve(name).normalize()
                require(path.startsWith(repository.toPath())) { "Git path escapes ${repository.name}" }
                val (build, directory) = deepest.firstOrNull { path.startsWith(it.second.toPath()) } ?: continue
                changes[build to directory.toPath().relativize(path).invariantSeparatorsPathString] = path
            }
        }
        val reasons = linkedMapOf<NodeId, MutableList<JsonObject>>()
        val matched = mutableSetOf<Pair<String, String>>()
        fun select(id: NodeId, reason: String, change: Pair<String, String>? = null, via: NodeId? = null) {
            val evidence = buildJsonObject {
                put("id", id.toString()); put("reason", reason)
                change?.let { put("build", it.first); put("path", it.second) }
                via?.let { put("via", it.toString()) }
            }
            reasons.getOrPut(id) { mutableListOf() }.also { if (evidence !in it) it += evidence }
            change?.let(matched::add)
        }
        val declaredFiles = model.declarations.filter { it.kind == DeclarationInputKind.File }.map {
            directories.getValue(it.build).resolve(it.path).toPath().normalize()
        }.toSet()
        val declarationChanges = changes.filterValues { it in declaredFiles }.keys
        for (change in declarationChanges) model.nodes.forEach { select(it.id, "Build declaration changed; conservatively select the composite", change) }
        for (node in model.nodes) {
            val owner = directories.getValue(node.id.build).toPath()
            val inputs = node.inputs.flatMap { files -> files.paths.map { FileInput(FileInputKind.File, it) } + files.declarations }
            if (inputs.isEmpty() && model.edges.none { it.from == node.id && it !is Edge.OrderedAfter })
                omission(node.id, "No declared file input coverage for this leaf", node.id.toString())
            for (input in inputs) {
                if (input.kind !in setOf(FileInputKind.File, FileInputKind.Tree)) {
                    omission(node.id, "Input identity needs its producer or configuration to resolve", input.identity)
                    continue
                }
                val path = owner.resolve(input.identity).normalize()
                if (input.includes.isNotEmpty() || input.excludes.isNotEmpty())
                    omission(node.id, "Tree filters conservatively select the whole declared tree", input.identity)
                for ((change, changed) in changes) if (changed == path || changed.startsWith(path)) {
                    select(node.id, if (input.kind == FileInputKind.Tree) "Changed path is in a declared input tree" else "Changed path is a declared input", change)
                }
            }
        }
        val known = model.nodes.mapTo(hashSetOf()) { it.id }
        val consumers = model.edges.filter { it !is Edge.OrderedAfter }.groupBy { it.to }
        val queue = ArrayDeque(reasons.keys)
        val visited = mutableSetOf<NodeId>()
        while (queue.isNotEmpty()) {
            val producer = queue.removeFirst()
            if (!visited.add(producer)) continue
            for (edge in consumers[producer].orEmpty()) if (edge.from in known) {
                select(edge.from, "Depends on an affected node through " + when (edge) {
                    is Edge.Includes -> "Includes"
                    is Edge.Consumes -> "Consumes"
                    is Edge.After -> "After"
                    is Edge.OrderedAfter -> error("Ordering is not a dependency")
                }, via = producer)
                queue.addLast(edge.from)
            }
        }
        val changeRows = changes.keys.map { (build, path) -> buildJsonObject {
            put("build", build); put("path", path); put("matched", (build to path) in matched)
        } }
        return buildJsonObject {
            put("truth", if (changedDeclarations(root, model).isEmpty()) "source" else "stale")
            put("selection", "conservative"); put("reuseAllowed", false)
            put("since", since); put("modelDigest", digest(encode(model)))
            put("selectedNodeCount", reasons.size); put("changedPathCount", changes.size)
            put("unmatchedChangeCount", changes.keys.count { it !in matched })
            put("omissionCount", omissions.distinct().size)
            put("coverage", "partial")
            put("coverageNote", "Declared inputs and dependency edges only; unresolved inputs, tree filters and unmatched changes remain explicit. This selection does not authorize receipt reuse.")
            put("nodes", JsonArray(reasons.toSortedMap(compareBy(NodeId::toString)).values.flatten()))
            put("changes", JsonArray(changeRows))
            put("omissions", JsonArray(omissions.distinct()))
            put("revisions", JsonArray(revisions))
        }
    }

    private fun affectedIgnored(repository: File, folder: String): Boolean {
        val process = ProcessBuilder(listOf("git", "-C", repository.path, "check-ignore", "-q", "--", "$folder/"))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment()["GIT_OPTIONAL_LOCKS"] = "0" }.start()
        try {
            check(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) { "Git inspection timed out in ${repository.name}" }
            return when (process.exitValue()) {
                0 -> true
                1 -> false
                else -> throw IllegalArgumentException("Cannot read the Git ignore rules of ${repository.name}")
            }
        } finally { process.destroyForcibly() }
    }

    private fun affectedGit(root: File, arguments: List<String>): String {
        val process = ProcessBuilder(listOf("git", "-C", root.path) + arguments)
            .redirectError(ProcessBuilder.Redirect.DISCARD).apply { environment()["GIT_OPTIONAL_LOCKS"] = "0" }.start()
        val output = java.util.concurrent.CompletableFuture.supplyAsync {
            process.inputStream.use { it.readNBytes(MaxAuxiliaryBytes + 1) }
        }
        try {
            check(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) { "Git inspection timed out in ${root.name}" }
            val bytes = output.get(1, java.util.concurrent.TimeUnit.SECONDS)
            require(process.exitValue() == 0) { "Cannot inspect Git reference or changes in ${root.name}; verify --since in that declared build" }
            require(bytes.size <= MaxAuxiliaryBytes) { "Git change inventory exceeds $MaxAuxiliaryBytes bytes" }
            return bytes.toString(Charsets.UTF_8)
        } finally { process.destroyForcibly() }
    }

    fun deploymentReceipts(root: File, ids: List<String>, environment: String): JsonObject {
        require(ids.size in 1..64 && ids.distinct().size == ids.size) { "Select 1 to 64 distinct deployment nodes" }
        require(environment.isNotBlank() && environment.none(Char::isISOControl)) { "Select an explicit deployment environment" }
        val scope = Environment(environment)
        val model = declaredModel(root)
        val byId = model.nodes.associateBy { it.id.toString() }
        val selected = ids.map { requireNotNull(byId[it]) { "Unknown build node $it" } }
        require(selected.all { it.effect == Effect.Deploy }) { "Select deployment nodes" }
        val changed = changedDeclarations(root, model)
        val receipts = selected.groupBy { it.id.build }.flatMap { (build, nodes) ->
            WorkerDeployKernel.receipts(root.resolve(model.builds.single { it.name == build }.directory), nodes.mapTo(mutableSetOf()) { it.id })
        }.filter { it.environment == scope }.groupBy { it.node }
        val result = buildJsonObject {
            put("truth", "recorded")
            put("declarationTruth", if (changed.isEmpty()) "source" else "stale")
            put("stale", changed.isNotEmpty())
            put("changedDeclarationCount", changed.size)
            put("changedDeclarations", buildJsonArray { changed.take(10).forEach { add("${it.build}:${it.path}") } })
            put("environment", environment)
            put("receipts", buildJsonObject {
                selected.forEach { node ->
                    val latest = receipts[node.id].orEmpty().groupBy { it.service }.values.map { versions ->
                        (versions.filter { it.action != "observe" }.ifEmpty { versions }).maxBy { it.finishedAtEpochMillis }
                    }.sortedBy { it.service.name }
                    put(node.id.toString(), json.encodeToJsonElement(latest))
                }
            })
        }
        require(result.toString().toByteArray(Charsets.UTF_8).size <= 192 * 1024) { "Deployment receipts exceed 192 KiB; select fewer nodes" }
        return result
    }

    fun node(root: File, id: String): Node = read(root).nodes.single { it.id.toString() == id }
    fun nodeDetails(root: File, id: String, collection: String? = null, offset: Int = 0, limit: Int = 10): JsonObject {
        require(offset >= 0 && limit in 1..10)
        val model = declaredModel(root)
        val changed = changedDeclarations(root, model)
        val selected = model.nodes.single { it.id.toString() == id }
        val details = buildJsonObject {
            put("truth", if (changed.isEmpty()) "source" else "stale")
            put("stale", changed.isNotEmpty())
            put("changedDeclarations", buildJsonArray { changed.forEach { add("${it.build}:${it.path}") } })
            put("omissionCounts", json.encodeToJsonElement(omissionCounts(model)))
            put("node", json.encodeToJsonElement(Node.serializer(), selected))
            put("effectiveHost", json.encodeToJsonElement(HostRequirement.serializer(), model.requiredHost(selected.id)))
            if (selected.kernel?.spec is KernelSpec.WranglerDeploy) {
                val spec = selected.kernel.spec.deployment
                val owner = root.resolve(model.builds.single { it.name == selected.id.build }.directory)
                if (WorkerDeployKernel.planFile(owner, selected.id, spec.environment).isFile)
                    put("deploymentPlan", json.encodeToJsonElement(WorkerDeployKernel.retained(owner, selected.id, spec.environment)))
                put("deploymentReceipts", json.encodeToJsonElement(WorkerDeployKernel.receipts(owner, selected.id)))
            }
            if (selected.kernel?.spec is KernelSpec.ServerRollout) {
                val spec = selected.kernel.spec.deployment
                val owner = root.resolve(model.builds.single { it.name == selected.id.build }.directory)
                if (WorkerDeployKernel.planFile(owner, selected.id, spec.environment).isFile)
                    put("deploymentPlan", json.encodeToJsonElement(ServerRolloutKernel.retained(owner, selected.id, spec.environment)))
                put("deploymentReceipts", json.encodeToJsonElement(WorkerDeployKernel.receipts(owner, selected.id)))
            }
            when (val spec = selected.kernel?.spec) {
                is KernelSpec.ServerImagePush -> {
                    val owner = root.resolve(model.builds.single { it.name == selected.id.build }.directory)
                    if (WorkerDeployKernel.planFile(owner, selected.id, spec.environment).isFile)
                        put("publicationPlan", json.encodeToJsonElement(InfrastructureShip.publication(owner, selected.id, spec.environment)))
                    put("deploymentReceipts", json.encodeToJsonElement(WorkerDeployKernel.receipts(owner, selected.id)))
                }
                is KernelSpec.Infrastructure -> {
                    val owner = root.resolve(model.builds.single { it.name == selected.id.build }.directory)
                    if (WorkerDeployKernel.planFile(owner, selected.id, spec.deployment.environment).isFile)
                        put("infrastructurePlan", json.encodeToJsonElement(InfrastructureShip.retained(owner, selected.id, spec.deployment.environment)))
                    put("deploymentReceipts", json.encodeToJsonElement(WorkerDeployKernel.receipts(owner, selected.id)))
                }
                else -> Unit
            }
            if (selected.kernel?.spec is KernelSpec.WorkerSecrets) {
                val spec = selected.kernel.spec.secrets.deployment
                val owner = root.resolve(model.builds.single { it.name == selected.id.build }.directory)
                if (WorkerSecretsKernel.planFile(owner, selected.id, spec.environment).isFile)
                    put("secretsPlan", json.encodeToJsonElement(WorkerSecretsKernel.retained(owner, selected.id, spec.environment)))
                put("deploymentReceipts", json.encodeToJsonElement(WorkerDeployKernel.receipts(owner, selected.id)))
            }
            if (selected.kernel?.spec is KernelSpec.DatabaseMigration) {
                val spec = selected.kernel.spec.migration
                val owner = root.resolve(model.builds.single { it.name == selected.id.build }.directory)
                if (MigrationKernel.planFile(owner, selected.id, spec.environment).isFile)
                    put("migrationPlan", json.encodeToJsonElement(MigrationKernel.retained(owner, selected.id, spec.environment)))
                put("deploymentReceipts", json.encodeToJsonElement(WorkerDeployKernel.receipts(owner, selected.id)))
            }
            put("edges", buildJsonArray { model.edges.filter { it.from == selected.id || it.to == selected.id }
                .forEach { add(json.encodeToJsonElement(Edge.serializer(), it)) } })
            put("omissions", buildJsonArray { model.omissions.filter { it.node == null || it.node == selected.id }
                .forEach { add(json.encodeToJsonElement(Omission.serializer(), it)) } })
        }
        val collections = mutableListOf<JsonElement>()
        fun bounded(value: JsonElement, path: String): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.mapValues { (key, child) -> bounded(child, "$path/${key.replace("~", "~0").replace("/", "~1")}") })
            is JsonArray -> {
                if (value.size > limit) collections += buildJsonObject {
                    put("path", path); put("total", value.size); put("nextOffset", limit)
                }
                JsonArray(value.take(limit).mapIndexed { index, child -> bounded(child, "$path/$index") })
            }
            else -> value
        }
        if (collection == null) {
            require(offset == 0) { "An offset requires a collection path" }
            val page = bounded(details, "").jsonObject
            return JsonObject(page + ("collections" to JsonArray(collections)))
        }
        require(collection.startsWith('/')) { "Expected a JSON pointer from collections" }
        val value = collection.drop(1).split('/').fold(details as JsonElement) { parent, part ->
            val key = part.replace("~1", "/").replace("~0", "~")
            when (parent) {
                is JsonObject -> parent.getValue(key)
                is JsonArray -> parent[key.toInt()]
                else -> error("Collection path has no child")
            }
        }
        require(value is JsonArray) { "Collection path must select an array" }
        val items = value.drop(offset).take(limit).mapIndexed { index, child -> bounded(child, "$collection/${offset + index}") }
        return buildJsonObject {
            put("truth", if (changed.isEmpty()) "source" else "stale"); put("stale", changed.isNotEmpty())
            put("nodeId", id); put("collection", collection)
            put("offset", offset); put("total", value.size); put("items", JsonArray(items))
            put("collections", JsonArray(collections))
            if (offset + limit < value.size) put("nextOffset", offset + limit)
        }
    }

    fun modelPage(root: File, view: String = "nodes", offset: Int = 0, limit: Int = 5): JsonObject {
        require(offset >= 0 && limit in 1..10)
        val model = declaredModel(root)
        val changed = changedDeclarations(root, model)
        val values = when (view) {
            "nodes" -> model.nodes.drop(offset).take(limit).map { node ->
                val encoded = json.encodeToJsonElement(Node.serializer(), node).jsonObject
                JsonObject(encoded.filterKeys { it in setOf("id", "kind", "title", "label", "effect", "host", "declaredAt") })
            }
            "edges" -> model.edges.drop(offset).take(limit).map { json.encodeToJsonElement(Edge.serializer(), it) }
            else -> error("Expected nodes or edges")
        }
        return buildJsonObject {
            put("truth", if (changed.isEmpty()) "source" else "stale"); put("schema", model.schema)
            put("stale", changed.isNotEmpty()); put("changedDeclarationCount", changed.size)
            put("changedDeclarations", buildJsonArray { changed.take(limit).forEach { add("${it.build}:${it.path}") } })
            if (changed.size > limit) put("omission", "Read nodeDetails collection /changedDeclarations for all changed declaration inputs")
            put("omissionCounts", json.encodeToJsonElement(omissionCounts(model)))
            put("producer", json.encodeToJsonElement(Producer.serializer(), model.producer))
            put("builds", buildJsonArray { model.builds.forEach { add(json.encodeToJsonElement(BuildIdentity.serializer(), it)) } })
            val total = if (view == "nodes") model.nodes.size else model.edges.size
            put("view", view); put("offset", offset); put("total", total)
            put(view, JsonArray(values))
            if (limit < total - offset) put("nextOffset", offset + limit)
        }
    }

    fun omissionCounts(model: BuildModel): Map<String, Int> = model.omissions.groupingBy { it.reason }.eachCount().toSortedMap()

    private fun status(root: File, model: BuildModel): JsonObject {
        val changed = changedDeclarations(root, model)
        return buildJsonObject {
            put("truth", if (changed.isEmpty()) "source" else "stale"); put("stale", changed.isNotEmpty())
            put("changedDeclarationCount", changed.size)
            put("changedDeclarations", buildJsonArray { changed.take(10).forEach { add("${it.build}:${it.path}") } })
            put("omissionCounts", json.encodeToJsonElement(omissionCounts(model)))
        }
    }

    private fun selected(model: BuildModel, selector: String?): List<Node> {
        if (selector == null) return model.nodes.filter { it.id.build == model.builds.single { build -> build.directory == "." }.name }
        model.nodes.singleOrNull { it.id.toString() == selector }?.let { return listOf(it) }
        val own = model.builds.single { it.directory == "." }.name
        val build = if (selector.startsWith(':')) own else selector.substringBefore(':')
        val project = if (selector.startsWith(':')) selector else selector.substringAfter(build).ifEmpty { ":" }
        return model.nodes.filter { it.id.build == build && it.id.project == project }.also {
            require(it.isNotEmpty()) { "Unknown build node or project: $selector" }
        }
    }

    private fun summary(model: BuildModel, node: Node): JsonObject = buildJsonObject {
        put("id", node.id.toString()); put("kind", node.kind.name); put("label", node.label); put("effect", node.effect.name)
        put("declaredAt", node.declaredAt?.let { json.encodeToJsonElement(it) } ?: JsonNull)
        put("kernel", node.kernel?.let { buildJsonObject {
            put("className", it.className); put("source", it.source?.let { source -> json.encodeToJsonElement(source) } ?: JsonNull)
            put("spec", it.spec?.let { spec -> buildJsonObject {
                val fields = json.encodeToJsonElement(KernelSpec.serializer(), spec).jsonObject
                put("type", fields.getValue("type")); put("fields", JsonArray(fields.keys.filter { key -> key != "type" }.map(::JsonPrimitive)))
            } } ?: JsonNull)
        } } ?: JsonNull)
        put("host", json.encodeToJsonElement(node.host)); put("effectiveHost", json.encodeToJsonElement(model.requiredHost(node.id)))
        val spec = node.kernel?.spec?.let { json.encodeToJsonElement(KernelSpec.serializer(), it).jsonObject }
        put("run", spec?.get("run") ?: JsonNull)
        put("tools", json.encodeToJsonElement(node.tools))
    }

    fun story(root: File, selector: String? = null, depth: Int = 8, offset: Int = 0): JsonObject {
        val model = declaredModel(root)
        val tree = tree(root, model, selector, depth, offset, 10, false)
        val modelDigest = digest(root.resolve(RelativePath))
        val current = !tree.getValue("stale").jsonPrimitive.boolean
        val nodes = model.nodes.associateBy { it.id.toString() }
        val targetsByIdentity = mutableMapOf<NodeId, MutableSet<String>>()
        fun collect(value: JsonObject) {
            val id = value.getValue("id").jsonPrimitive.content
            val node = nodes.getValue(id)
            val tasks = (node.invocation as? Invocation.Gradle)?.tasks.orEmpty().map { NodeId.task(node.id.build, it) }
            (tasks + node.id).forEach { targetsByIdentity.getOrPut(it) { mutableSetOf() }.add(id) }
            value.getValue("children").jsonArray.forEach { edge -> (edge.jsonObject["node"] as? JsonObject)?.let(::collect) }
        }
        tree.getValue("roots").jsonArray.forEach { collect(it.jsonObject) }
        val latest = mutableMapOf<String, JsonObject>()
        model.builds.asSequence().flatMap { build -> artifactFiles(root.resolve(build.directory).resolve(GradleProtocol.ReceiptDirectory)).asSequence() }
            .distinctBy(File::getCanonicalPath).forEach { file ->
                val receipt = readReceipt(file)
                val matches = (receipt.requestedNodes.asSequence() + receipt.tasks.asSequence().map { it.task })
                    .flatMap { targetsByIdentity[it].orEmpty().asSequence() }.toSet()
                if (matches.isNotEmpty()) {
                    val summary = buildJsonObject {
                        put("truth", "recorded"); put("run", receipt.run); put("status", receipt.status.name); put("dryRun", receipt.dryRun)
                        put("finishedAtEpochMillis", receipt.finishedAtEpochMillis); put("path", file.absolutePath)
                        put("matchesCurrentModel", current && receipt.modelDigest == modelDigest)
                    }
                    matches.forEach { id ->
                        if (latest[id]?.getValue("finishedAtEpochMillis")?.jsonPrimitive?.long?.let { it >= receipt.finishedAtEpochMillis } != true) latest[id] = summary
                    }
                }
            }
        fun branch(value: JsonObject): JsonObject {
            val node = nodes.getValue(value.getValue("id").jsonPrimitive.content)
            val last = latest[node.id.toString()]
            return buildJsonObject {
                value.forEach { (key, field) -> put(key, field) }
                put("lastReceipt", last ?: buildJsonObject {
                    put("truth", "unavailable"); put("omission", "No retained receipt")
                })
                put("children", JsonArray(value.getValue("children").jsonArray.map { child ->
                    val edge = child.jsonObject
                    JsonObject(edge.mapValues { (key, field) -> if (key == "node") branch(field.jsonObject) else field })
                }))
            }
        }
        val roots = tree.getValue("roots").jsonArray.map { branch(it.jsonObject) }
        fun code(value: String): String {
            val marker = "`".repeat((Regex("`+").findAll(value).maxOfOrNull { it.value.length } ?: 0) + 1)
            return marker + " " + value.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ") + " " + marker
        }
        val markdown = buildString {
            appendLine("# Build story")
            appendLine()
            appendLine("Workspace: " + code(root.canonicalPath))
            appendLine()
            appendLine("Declarations: " + tree.getValue("truth").jsonPrimitive.content + ". Run states are recorded observations.")
            appendLine()
            fun node(value: JsonObject, indent: String = "", relation: String = "") {
                appendLine(indent + "- " + relation + code(value.getValue("id").jsonPrimitive.content) + " · " +
                    value.getValue("kind").jsonPrimitive.content + " · " + value.getValue("effect").jsonPrimitive.content)
                val receipt = value.getValue("lastReceipt").jsonObject
                if (receipt.getValue("truth") == JsonPrimitive("unavailable")) appendLine(indent + "  - Last run: unavailable (no retained receipt).")
                else appendLine(indent + "  - Last run: " + code(receipt.getValue("run").jsonPrimitive.content) + " · " +
                    receipt.getValue("status").jsonPrimitive.content + " (recorded; matches current model: " +
                    receipt.getValue("matchesCurrentModel").jsonPrimitive.content + "; dry run: " + receipt.getValue("dryRun").jsonPrimitive.content + ").")
                (value["declaredAt"] as? JsonObject)?.let { source ->
                    appendLine(indent + "  - Declaration: " + code(source.getValue("file").jsonPrimitive.content + ":" + (source["line"]?.jsonPrimitive?.contentOrNull ?: "unknown")))
                }
                (value["kernel"] as? JsonObject)?.let { appendLine(indent + "  - Kernel: " + code(it.getValue("className").jsonPrimitive.content)) }
                if (value["cycle"] == JsonPrimitive(true)) appendLine(indent + "  - Cycle: already shown above.")
                for (child in value.getValue("children").jsonArray) {
                    val edge = child.jsonObject
                    val relation = edge.getValue("relationship").jsonObject.getValue("type").jsonPrimitive.content.substringAfterLast('.')
                    val target = edge["node"] as? JsonObject
                    if (target == null) appendLine(indent + "  - " + relation + ": " + code(edge.getValue("id").jsonPrimitive.content) + " (declaration unavailable).")
                    else node(target, indent + "  ", "$relation: ")
                }
                val more = value.getValue("more").jsonPrimitive.int
                if (more > 0) appendLine(indent + "  - $more unexpanded relationships; inspect this node with build tree.")
            }
            roots.forEach { node(it) }
            if (roots.isEmpty()) appendLine("No roots on this page.")
            tree["nextOffset"]?.let { appendLine(); appendLine("More roots: continue at offset " + it.jsonPrimitive.content + ".") }
        }
        return JsonObject(tree + ("roots" to JsonArray(roots)) + ("markdown" to JsonPrimitive(markdown)))
    }

    fun tree(root: File, selector: String? = null, depth: Int = 2, offset: Int = 0, limit: Int = 10, expand: Boolean = false): JsonObject =
        tree(root, declaredModel(root), selector, depth, offset, limit, expand)

    private fun tree(root: File, model: BuildModel, selector: String?, depth: Int, offset: Int, limit: Int, expand: Boolean): JsonObject {
        require(depth in 0..8 && offset >= 0 && limit in 1..20)
        val status = status(root, model)
        val byId = model.nodes.associateBy { it.id }
        val outgoing = model.edges.groupBy { it.from }
        val chosen = selected(model, selector)
        val chosenIds = chosen.map { it.id }.toSet()
        val included = model.edges.filter { it.from in chosenIds }.map { it.to }.toSet()
        val roots = if (chosen.size == 1) chosen else chosen.filter { it.id !in included }.ifEmpty { chosen.take(1) }
        var remaining = 200
        fun branch(node: Node, level: Int, ancestors: Set<NodeId>): JsonObject {
            remaining--
            val related = outgoing[node.id].orEmpty()
            val cycle = node.id in ancestors
            val children = mutableListOf<JsonElement>()
            if (!cycle && level > 0) for (edge in related.take(limit)) {
                if (remaining <= 0) break
                children += buildJsonObject {
                    put("relationship", json.encodeToJsonElement(Edge.serializer(), edge))
                    val target = byId[edge.to]
                    if (target == null) { put("id", edge.to.toString()); put("omission", "Referenced producer has no declaration model") }
                    else put("node", branch(target, level - 1, ancestors + node.id))
                }
            }
            return buildJsonObject {
                summary(model, node).forEach { (key, value) -> put(key, value) }
                put("children", JsonArray(children)); put("more", related.size - children.size)
                if (cycle) put("cycle", true)
                if (expand) {
                    if (status.getValue("stale").jsonPrimitive.boolean) put("planOmission", "A stale declaration cannot reuse a retained Gradle plan")
                    else {
                        val plan = retainedPlan(root, node.id.toString())
                        if (plan == null) put("planOmission", "No retained exact Gradle plan; request build plan ${node.id} to configure Gradle explicitly")
                        else put("gradlePlan", planPage(plan))
                    }
                }
            }
        }
        val page = buildJsonArray {
            for (node in roots.drop(offset).take(limit)) {
                if (remaining <= 0) break
                add(branch(node, depth, emptySet()))
            }
        }
        return buildJsonObject {
            status.forEach { (key, value) -> put(key, value) }
            put("selector", selector?.let(::JsonPrimitive) ?: JsonNull); put("depth", depth); put("offset", offset); put("totalRoots", roots.size)
            put("roots", page)
            if (offset + page.size < roots.size) put("nextOffset", offset + page.size)
            put("nodeBudget", 200); put("expanded", expand)
        }
    }

    fun explain(root: File, id: String, offset: Int = 0, limit: Int = 10): JsonObject {
        require(offset >= 0 && limit in 1..20)
        val model = declaredModel(root)
        val node = model.nodes.single { it.id.toString() == id }
        val spec = node.kernel?.spec
        val fields = spec?.let { json.encodeToJsonElement(KernelSpec.serializer(), it).jsonObject.filterKeys { key -> key != "type" } }.orEmpty()
        val options = model.buildOptions(node.id)
        val nonDefaults = spec?.let { Json(json) { encodeDefaults = false }.encodeToJsonElement(KernelSpec.serializer(), it).jsonObject }.orEmpty()
        val definition = spec?.let {
            model.builds.firstNotNullOfOrNull { build ->
                val owner = root.resolve(build.directory)
                JvmEntry.sourceSite(it.javaClass, owner, build.name, listOf("dependeasy/model/src/main/kotlin", "model/src/main/kotlin").map(owner::resolve))
            }
        }
        val bounded = ((nodeDetails(root, id).getValue("node").jsonObject["kernel"] as? JsonObject)?.get("spec") as? JsonObject).orEmpty()
        return buildJsonObject {
            status(root, model).forEach { (key, value) -> put(key, value) }
            put("node", summary(model, node)); put("offset", offset); put("totalFields", fields.size)
            put("callPath", json.encodeToJsonElement(node.declaredAt?.callPath.orEmpty()))
            put("fields", buildJsonArray { fields.entries.drop(offset).take(limit).forEach { (name, _) -> add(buildJsonObject {
                put("name", name); put("value", bounded[name] ?: JsonNull)
                put("matchesDeclaredDefault", name !in nonDefaults)
                put("definedAt", definition?.let { json.encodeToJsonElement(it) } ?: JsonNull)
            }) } })
            put("totalOptions", options.size)
            put("options", buildJsonArray { options.drop(offset).take(limit).forEach { input -> add(buildJsonObject {
                put("build", input.build); json.encodeToJsonElement(input.option).jsonObject.forEach { (key, value) -> put(key, value) }
            }) } })
            put("provenance", "Values are retained spec facts. Default equality does not prove the caller omitted the argument. Option source records the actual resolution origin.")
            put("collections", nodeDetails(root, id).getValue("collections"))
            if (spec == null) put("omission", "This node has no recorded kernel spec")
            if (offset + limit < maxOf(fields.size, options.size)) put("nextOffset", offset + limit)
        }
    }

    fun kernels(root: File, selector: String? = null, offset: Int = 0, limit: Int = 10): JsonObject {
        require(offset >= 0 && limit in 1..20)
        val model = declaredModel(root)
        val groups = selected(model, selector).filter { it.kernel != null }.groupBy { requireNotNull(it.kernel).className }.toSortedMap()
        return buildJsonObject {
            status(root, model).forEach { (key, value) -> put(key, value) }
            put("offset", offset); put("total", groups.size)
            put("kernels", buildJsonArray { groups.entries.drop(offset).take(limit).forEach { (name, nodes) -> add(buildJsonObject {
                put("className", name)
                put("source", nodes.firstNotNullOfOrNull { it.kernel?.source }?.let { json.encodeToJsonElement(it) } ?: JsonNull)
                put("nodeCount", nodes.size); put("nodes", JsonArray(nodes.take(10).map { JsonPrimitive(it.id.toString()) }))
                put("specs", JsonArray(nodes.mapNotNull { it.kernel?.spec }.map { spec ->
                    val fields = json.encodeToJsonElement(KernelSpec.serializer(), spec).jsonObject
                    buildJsonObject { put("type", fields.getValue("type")); put("fields", JsonArray(fields.keys.filter { it != "type" }.map(::JsonPrimitive))) }
                }.distinct()))
                put("tools", json.encodeToJsonElement(nodes.flatMap { it.tools }.distinct()))
                put("missingSpecs", nodes.count { it.kernel?.spec == null })
            }) } })
            if (offset + limit < groups.size) put("nextOffset", offset + limit)
        }
    }

    fun retainedPlan(root: File, id: String): GradlePlan? {
        val node = node(root, id)
        val digest = digest(root.resolve(RelativePath))
        return artifactFiles(root.resolve(GradleProtocol.PlanDirectory)).sortedByDescending(File::lastModified)
            .asSequence().map { json.parseToJsonElement(boundedText(it)).jsonObject }
            .firstOrNull { it["node"] == json.encodeToJsonElement(NodeId.serializer(), node.id) && it["modelDigest"] == JsonPrimitive(digest) }
            ?.let { validatePlan(json.decodeFromJsonElement<GradlePlan>(it)) }
    }

    fun planPage(plan: GradlePlan, offset: Int = 0, limit: Int = 10): JsonObject {
        require(offset >= 0 && limit in 1..20)
        val encoded = json.encodeToJsonElement(GradlePlan.serializer(), plan).jsonObject
        return buildJsonObject {
            encoded.filterKeys { it != "tasks" }.forEach { (key, value) -> put(key, value) }
            put("offset", offset); put("totalTasks", plan.tasks.size)
            put("tasks", buildJsonArray { plan.tasks.drop(offset).take(limit).forEach {
                add(json.encodeToJsonElement(PlannedGradleTask.serializer(), it)) } })
            if (offset + limit < plan.tasks.size) put("nextOffset", offset + limit)
        }
    }

    fun receiptPage(root: File, id: String, run: String? = null, offset: Int = 0, limit: Int = 10): JsonObject {
        require(offset >= 0 && limit in 1..20)
        val model = declaredModel(root)
        val node = model.nodes.single { it.id.toString() == id }
        val taskIds = (node.invocation as? Invocation.Gradle)?.tasks.orEmpty().map { NodeId.task(node.id.build, it) }.toSet()
        var totalRuns = 0
        var selection: Pair<File, RunReceipt>? = null
        val recent = mutableListOf<JsonObject>()
        model.builds.asSequence().flatMap { build -> artifactFiles(root.resolve(build.directory).resolve(GradleProtocol.ReceiptDirectory)) }
            .distinctBy(File::getCanonicalPath).forEach { file ->
                val receipt = readReceipt(file)
                if (node.id !in receipt.requestedNodes && receipt.tasks.none { it.task in taskIds }) return@forEach
                totalRuns++
                recent += buildJsonObject {
                    put("run", receipt.run); put("status", receipt.status.name); put("finishedAtEpochMillis", receipt.finishedAtEpochMillis)
                    put("path", file.absolutePath); put("dryRun", receipt.dryRun)
                }
                recent.sortByDescending { it.getValue("finishedAtEpochMillis").jsonPrimitive.long }
                if (recent.size > 20) recent.removeLast()
                if ((run == null || receipt.run == run) &&
                    (selection?.second?.finishedAtEpochMillis?.let { receipt.finishedAtEpochMillis > it } ?: true)) selection = file to receipt
            }
        val selected = selection
        return buildJsonObject {
            put("node", id); put("truth", if (selected == null) "unavailable" else "recorded"); put("totalRuns", totalRuns)
            put("runs", JsonArray(recent))
            if (selected == null) { put("omission", if (run == null) "No retained receipt" else "Requested receipt is unavailable"); return@buildJsonObject }
            val receipt = selected.second
            val encoded = json.encodeToJsonElement(RunReceipt.serializer(), receipt.copy(tasks = emptyList(), resolvedOptions = emptyList())).jsonObject
            put("receipt", buildJsonObject {
                encoded.filterKeys { it !in setOf("tasks", "resolvedOptions") }.forEach { (key, value) -> put(key, value) }
                put("offset", offset); put("totalTasks", receipt.tasks.size)
                put("totalOptions", receipt.resolvedOptions.size)
                put("resolvedOptions", json.encodeToJsonElement(receipt.resolvedOptions.drop(offset).take(limit)))
                put("tasks", buildJsonArray { receipt.tasks.drop(offset).take(limit).forEach {
                    add(json.encodeToJsonElement(TaskObservation.serializer(), it)) } })
                if (offset + limit < maxOf(receipt.tasks.size, receipt.resolvedOptions.size)) put("nextOffset", offset + limit)
            })
            put("path", selected.first.absolutePath); put("sha256", digest(selected.first))
            put("matchesCurrentModel", receipt.modelDigest == digest(root.resolve(RelativePath)) && changedDeclarations(root, declaredModel(root)).isEmpty())
        }
    }

    private fun artifactFiles(directory: File): List<File> = directory.listFiles().orEmpty().filter {
        it.isFile && it.extension == "json" && !Files.isSymbolicLink(it.toPath()) && it.canonicalFile.parentFile == directory.canonicalFile
    }.map(File::getCanonicalFile)

    fun encode(model: BuildModel): String = json.encodeToString(model) + "\n"
    fun encode(node: Node): String = json.encodeToString(node)
    fun decodeNode(text: String): Node = json.decodeFromString(text)
    fun readPlan(file: File): GradlePlan = validatePlan(json.decodeFromString<GradlePlan>(boundedText(file)))
    private fun validatePlan(plan: GradlePlan): GradlePlan = plan.also {
        require(it.schema == 1) { "Unsupported Gradle plan schema" }
        require(it.tasks.map { task -> task.id }.distinct().size == it.tasks.size) { "Duplicate planned task" }
        val selected = it.tasks.map { task -> task.id }.toSet()
        require(it.tasks.all { task -> task.dependencies.all(selected::contains) }) { "Unknown planned dependency" }
    }
    fun readReceipt(file: File): RunReceipt = json.decodeFromString<RunReceipt>(boundedText(file)).also {
        require(it.schema == 1) { "Unsupported Gradle receipt schema" }
        require(it.finishedAtEpochMillis >= it.startedAtEpochMillis) { "Invalid receipt duration" }
    }
    fun readRequest(file: File): GradleRequest = json.decodeFromString<GradleRequest>(boundedText(file)).also {
        require(it.schema == 1) { "Unsupported Gradle request schema" }
    }
    fun readRunResult(file: File): GradleRunResult = json.decodeFromString<GradleRunResult>(boundedText(file)).also {
        require(it.schema == 1) { "Unsupported Gradle run-result schema" }
    }
    private fun boundedText(file: File): String = file.inputStream().use {
        val bytes = it.readNBytes(MaxAuxiliaryBytes + 1)
        require(bytes.size <= MaxAuxiliaryBytes) { "Build artifact exceeds $MaxAuxiliaryBytes bytes" }
        bytes.toString(Charsets.UTF_8)
    }
    fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
}
