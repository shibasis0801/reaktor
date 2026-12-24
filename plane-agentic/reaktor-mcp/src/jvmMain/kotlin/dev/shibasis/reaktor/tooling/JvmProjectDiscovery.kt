package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.WorkspaceInfrastructure

import dev.shibasis.reaktor.tooling.delivery.BuildDeclarations
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import dev.shibasis.dependeasy.model.ExternalFolders
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

data class PreparedProcessExecution(
    val plan: TaskPlan,
    val request: ProcessExecutionRequest,
)

class SafetyApprovalRequiredException(val task: ToolingTask) : IllegalStateException(
    "Task '${task.id.value}' requires explicit approval: " +
        (task.safety.reason ?: task.safety.classification.name),
)

private class DiscoveredWorkspaceState(
    val catalog: ToolingCatalog,
    val bindings: Map<TaskId, JvmTaskBinding>,
    val clock: () -> Long,
) {
    val tasksById: Map<TaskId, ToolingTask> by lazy { catalog.tasks.associateBy { it.id } }
}

/** A discovered catalog plus the private argv bindings used to create an executable plan. */
class DiscoveredJvmWorkspace private constructor(
    private val state: Lazy<DiscoveredWorkspaceState>,
    private val verifyBeforeResolve: (() -> Unit)? = null,
) : TaskPlanningPort {
    internal constructor(
        catalog: ToolingCatalog,
        bindings: Map<TaskId, JvmTaskBinding>,
        clock: () -> Long,
    ) : this(lazyOf(DiscoveredWorkspaceState(catalog, bindings, clock)), null)

    private fun resolved(): DiscoveredWorkspaceState {
        if (!state.isInitialized()) verifyBeforeResolve?.invoke()
        return state.value
    }

    val catalog: ToolingCatalog get() = resolved().catalog

    override suspend fun plan(invocation: TaskInvocation): TaskPlan = prepare(invocation).plan

    fun prepare(invocation: TaskInvocation, environment: Map<String, String> = emptyMap(),
                sensitiveEnvironmentKeys: Set<String> = emptySet(),
                reviewedPlan: dev.shibasis.dependeasy.model.workspace.GradlePlan? = null): PreparedProcessExecution {
        val current = resolved()
        val task = current.tasksById[invocation.taskId]
            ?: throw IllegalArgumentException("Unknown task '${invocation.taskId.value}'")
        task.unavailableReason?.let { reason ->
            error("Task '${task.id.value}' is unavailable: $reason")
        }
        val binding = current.bindings[invocation.taskId]
            ?: throw IllegalStateException("Task '${invocation.taskId.value}' has no JVM execution adapter")
        val definitionSeal = binding.definitionSeal.value
        check(definitionSeal.currentDigest() == definitionSeal.digest) {
            "Task definition changed after planning; refresh the catalog before planning '${task.id.value}'"
        }
        val inputSecrets = task.inputs
            .filter { it.sensitive }
            .mapNotNull { invocation.inputs[it.name] }
            .toSet()
        val argumentSecrets = invocation.arguments.sensitiveArgumentValues()
        val resolvedEnvironment = binding.environment + environment
        val resolvedSensitiveKeys = binding.sensitiveEnvironmentKeys + sensitiveEnvironmentKeys
        val redactions = binding.redactions + inputSecrets + argumentSecrets + resolvedSensitiveKeys.mapNotNull(resolvedEnvironment::get)
        val gradle = task.attributes["buildNode"]?.let { encoded ->
            GradleBuildPlanner().prepare(binding.workingDirectory, binding.argv.first(),
                dev.shibasis.dependeasy.model.BuildModelReader.decodeNode(encoded), invocation.arguments, definitionSeal, redactions, resolvedEnvironment, resolvedSensitiveKeys, reviewedPlan)
        }
        val argv = gradle?.argv ?: (binding.argv + invocation.arguments)
        val request = AdHocProcessPlan.create(
            argv = argv,
            workingDirectory = binding.workingDirectory,
            taskId = task.id,
            safety = task.safety,
            invocation = invocation.redacted(task, argumentSecrets),
            environment = resolvedEnvironment,
            sensitiveEnvironmentKeys = resolvedSensitiveKeys,
            redactions = redactions,
            timeoutMillis = binding.timeoutMillis,
            nowEpochMillis = current.clock(),
            workspaceId = current.catalog.workspace.id,
            fingerprintContext = listOf(
                task.provenance.source,
                task.provenance.path.orEmpty(),
                (gradle?.seal ?: definitionSeal).digest,
            ) + gradle?.facts.orEmpty(),
            artifacts = gradle?.artifacts.orEmpty(),
            definitionSeal = gradle?.seal ?: definitionSeal,
        )
        return PreparedProcessExecution(
            plan = request.plan,
            request = request,
        )
    }

    internal companion object {
        fun deferred(
            verifyBeforeResolve: (() -> Unit)? = null,
            load: () -> DiscoveredJvmWorkspace,
        ): DiscoveredJvmWorkspace = DiscoveredJvmWorkspace(
            state = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { load().state.value },
            verifyBeforeResolve = verifyBeforeResolve,
        )
    }

    private fun TaskInvocation.redacted(task: ToolingTask, argumentSecrets: Set<String>): TaskInvocation {
        val sensitiveNames = task.inputs.filter { it.sensitive }.mapTo(mutableSetOf()) { it.name }
        return copy(
            inputs = inputs.mapValues { (key, value) -> if (key in sensitiveNames) "[REDACTED]" else value },
            arguments = arguments.map { argument ->
                argumentSecrets.fold(argument) { value, secret -> value.replace(secret, "[REDACTED]") }
            },
        )
    }
}

private fun List<String>.sensitiveArgumentValues(): Set<String> {
    val arguments = this
    return buildSet {
    arguments.forEachIndexed { index, argument ->
        val normalized = argument.lowercase().replace('_', '-').trimStart('-')
        val isSensitiveFlag = listOf("token", "password", "secret", "api-key", "private-key", "credential")
            .any(normalized::contains)
        if (isSensitiveFlag) {
            argument.substringAfter('=', missingDelimiterValue = "").takeIf(String::isNotBlank)?.let(::add)
            arguments.getOrNull(index + 1)?.takeUnless { it == "--" }?.takeIf(String::isNotBlank)?.let(::add)
        }
    }
    }
}

internal data class JvmTaskBinding(
    val argv: List<String>,
    val workingDirectory: File,
    val definitionSeal: Lazy<ProcessDefinitionSeal>,
    val environment: Map<String, String> = emptyMap(),
    val sensitiveEnvironmentKeys: Set<String> = emptySet(),
    val redactions: Set<String> = emptySet(),
    val timeoutMillis: Long? = null,
)

class JvmProjectDiscovery(
    private val clock: () -> Long = System::currentTimeMillis,
) : WorkspaceDiscoveryPort {
    override suspend fun discover(startPath: String): ToolingCatalog? =
        discoverWorkspace(File(startPath))?.catalog

    /**
     * Returns a lightweight [DiscoveredJvmWorkspace] handle that defers filesystem/model
     * discovery until [DiscoveredJvmWorkspace.catalog] or [DiscoveredJvmWorkspace.prepare]
     * is actually needed, verifying [verifyBeforeResolve] before materializing bindings.
     */
    fun deferredWorkspace(
        start: File = File(System.getProperty("user.dir")),
        verifyBeforeResolve: (() -> Unit)? = null,
    ): DiscoveredJvmWorkspace {
        val canonical = start.canonicalFile
        return DiscoveredJvmWorkspace.deferred(verifyBeforeResolve) {
            discoverWorkspace(canonical)
                ?: throw IllegalStateException("No Reaktor tooling workspace found at ${canonical.path}")
        }
    }

    fun discoverWorkspace(start: File = File(System.getProperty("user.dir"))): DiscoveredJvmWorkspace? {
        val root = locateRoot(start) ?: return null
        val declarationsText = mutableMapOf<File, String>()
        fun declaration(file: File): JsonObject? {
            if (!file.isFile || file.length() > 1_048_576) return null
            return runCatching {
                val text = declarationsText.getOrPut(file.canonicalFile) { file.readText() }
                Json.parseToJsonElement(text).jsonObject
            }.getOrNull()
        }
        val manifest = File(root, "package.json")
        val packageJson = declaration(manifest)
        val reaktor = packageJson?.get("reaktor") as? JsonObject ?: JsonObject(emptyMap())
        val workspace = ToolingWorkspace(
            id = WorkspaceId("workspace-${sha256(root.canonicalFile.absolutePath).take(24)}"),
            name = reaktor.string("name") ?: packageJson?.string("name") ?: root.name,
            root = root.canonicalFile.absolutePath,
            kind = WorkspaceKind.Reaktor,
            attributes = mapOf("manifest" to if (packageJson == null) BuildDeclarations.Report else manifest.name),
        )
        if (packageJson == null) {
            val ownership = root.resolve(ExternalFolders.PolicyFile)
            if (declaration(ownership) == null || !isGradleComposite(root)) return null
            val builder = TaskCatalogBuilder(root, emptyMap(), declarationsText, ownership)
            return bindGradle(root, workspace, builder, declarationsText)
        }
        val scripts = packageJson.stringMap("scripts")
        val authoredScripts = PackageScriptCommands.authoredScripts(packageJson)
        val workspaces = PackageWorkspaces.paths(root) { file ->
            declarationsText.getOrPut(file.canonicalFile) { file.readText() }
        }
        val targetPaths = targetPaths(root, workspaces)
        val ownership = ExternalFolders(root)
        val declaredTargets = ownership.projectDirectories().filterValues {
            !it.toPath().startsWith(root.canonicalFile.toPath())
        }.mapValues { (_, directory) -> directory.relativeTo(root.canonicalFile).invariantSeparatorsPath }
        val workers = WorkspaceInfrastructure.workers(root).associate { directory ->
            directory.name to directory.relativeTo(root.canonicalFile).invariantSeparatorsPath
        }
        val targets = (targetPaths.associateBy { it.substringAfterLast('/') } + declaredTargets + workers).map { (targetName, path) ->
            ToolingTarget(
                id = "target/$targetName",
                name = targetName,
                kind = TargetKind.Unknown,
                path = path,
            )
        }
        val resources = buildResources(reaktor)
        val taskBuilder = TaskCatalogBuilder(root, scripts, declarationsText)
        authoredScripts.toSortedMap().forEach { (script, body) ->
            taskBuilder.npmTask(
                id = "npm/$script",
                label = script,
                script = script,
                body = body,
                workingDirectory = root,
                provenancePath = "package.json#scripts.$script",
            )
        }
        targets.forEach { target ->
            val targetDir = File(root, target.path)
            declaration(File(targetDir, "package.json"))?.let(PackageScriptCommands::authoredScripts)?.toSortedMap()?.forEach { (script, body) ->
                taskBuilder.npmTask(
                    id = "target/${target.name}/npm/$script",
                    label = "${target.name}: $script",
                    script = script,
                    body = body,
                    workingDirectory = targetDir,
                    targetId = target.id,
                    provenancePath = "${target.path}/package.json#scripts.$script",
                )
            }
        }
        return bindGradle(root, workspace, taskBuilder, declarationsText, targets, resources)
    }

    private fun bindGradle(
        root: File,
        workspace: ToolingWorkspace,
        taskBuilder: TaskCatalogBuilder,
        declarationsText: MutableMap<File, String>,
        targets: List<ToolingTarget> = emptyList(),
        resources: List<ToolingResource> = emptyList(),
    ): DiscoveredJvmWorkspace {
        runCatching { BuildDeclarations.read(root) }.getOrDefault(emptyList()).also {
            val report = BuildModelReader.workspaceRoot(root).resolve(BuildDeclarations.Report).canonicalFile
            if (report.isFile) declarationsText[report] = report.readText()
        }.forEach { target ->
            taskBuilder.gradleTask(target.node.id.toString(), target.node.label, target.task, null,
                target.node.declaredAt?.let { "${it.build}/${it.file}:${it.line}" } ?: BuildDeclarations.Report,
                target.kind, target)
        }
        return DiscoveredJvmWorkspace(
            catalog = ToolingCatalog(
                workspace = workspace,
                targets = targets,
                resources = resources,
                tasks = taskBuilder.tasks.sortedBy { it.id.value },
                providers = taskBuilder.providerStates(),
                generatedAtEpochMillis = clock(),
            ),
            bindings = taskBuilder.bindings,
            clock = clock,
        )
    }

    companion object {
        fun locateRoot(start: File): File? {
            var directory: File? = if (start.isDirectory) start.absoluteFile else start.absoluteFile.parentFile
            while (directory != null) {
                val manifest = File(directory, "package.json")
                val json = parseObject(manifest)
                if (json != null && (json.containsKey("reaktor") || readableBuildModel(directory) != null)) return directory.canonicalFile
                if (json == null && isGradleComposite(directory)) return directory.canonicalFile
                directory = directory.parentFile
            }
            return null
        }

        private fun isGradleComposite(directory: File): Boolean {
            if (!directory.resolve(ExternalFolders.PolicyFile).isFile) return false
            if (!Files.notExists(directory.resolve("package.json").toPath(), LinkOption.NOFOLLOW_LINKS)) return false
            return runCatching {
                ExternalFolders(directory).compositeRoot() == directory.canonicalFile &&
                    directory.resolve(BuildDeclarations.Report).isFile
            }.getOrDefault(false)
        }

        internal fun parseObject(file: File): JsonObject? {
            if (!file.isFile || file.length() > 1_048_576) return null
            return runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
        }

        private fun targetPaths(root: File, workspaces: List<String>): List<String> =
            listOf("services", "targets").flatMap { parent ->
                val folder = File(root, parent)
                val workspaceNames = workspaces
                    .filter { it.startsWith("$parent/") && !it.contains('*') }
                    .map { it.substringAfterLast('/') }
                val filesystemTargets = folder.listFiles().orEmpty().filter(File::isDirectory)
                val names = (workspaceNames + filesystemTargets.map(File::getName)).map { name ->
                    val directory = File(folder, name)
                    filesystemTargets.firstOrNull { physical ->
                        directory.isDirectory && java.nio.file.Files.isSameFile(directory.toPath(), physical.toPath())
                    }?.name ?: name
                }
                names.map { "$parent/$it" }
            }.distinctBy { it.substringAfterLast('/') }
                .sortedBy { it.substringAfterLast('/') }

        private fun buildResources(reaktor: JsonObject): List<ToolingResource> {
            val stores = (reaktor["stores"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
                .map { store ->
                    ToolingResource(
                        id = "store/$store",
                        provider = "workspace",
                        kind = "store",
                        name = store,
                    )
                }
            val cloud = (reaktor["cloud"] as? JsonObject)
                ?.mapNotNull { (name, value) ->
                    value.jsonPrimitive.contentOrNull?.let { provider ->
                        ToolingResource(
                            id = "cloud/$name",
                            provider = provider,
                            kind = "cloud-binding",
                            name = name,
                        )
                    }
                }
                .orEmpty()
            return (stores + cloud).sortedBy { it.id }
        }
    }
}

private class TaskCatalogBuilder(
    private val root: File,
    private val rootScripts: Map<String, String>,
    private val declarationsText: Map<File, String>,
    private val workspaceDeclaration: File = root.resolve("package.json"),
) {
    val tasks = mutableListOf<ToolingTask>()
    val bindings = linkedMapOf<TaskId, JvmTaskBinding>()
    private val buildRoot = BuildModelReader.workspaceRoot(root)
    private val declarationDigests = mutableMapOf<File, String>()
    private val sourceText = mutableMapOf<File, Pair<String, String>>()
    private val gradleDefinitionSeal = lazy {
        val declarations = mapOf(workspaceDeclaration.canonicalFile to declarationDigest(workspaceDeclaration))
        checkDeclarations(declarations)
        val wrapper = File(buildRoot, if (System.getProperty("os.name").startsWith("Windows")) "gradlew.bat" else "gradlew")
        val definitionFiles = listOfNotNull(
            wrapper,
            workspaceDeclaration,
            File(buildRoot, "settings.gradle.kts").takeIf(File::isFile)
                ?: File(buildRoot, "settings.gradle").takeIf(File::isFile),
            File(buildRoot, "build.gradle.kts").takeIf(File::isFile)
                ?: File(buildRoot, "build.gradle").takeIf(File::isFile),
            File(buildRoot, "gradle.properties").takeIf(File::isFile),
        )
        val metadata = definitionFiles.associateWith(DefinitionDigestCache::metadataOf)
        val definitionDirectories = buildList {
            add(ProcessDefinitionDirectory(root, GRADLE_DEFINITION_SUFFIXES))
            File(root, "buildSrc").takeIf(File::isDirectory)?.let {
                add(ProcessDefinitionDirectory(it))
            }
            gradleSourceRoots(root).roots.filter(File::isDirectory)
                .forEach { add(ProcessDefinitionDirectory(it, GRADLE_DEFINITION_SUFFIXES)) }
        }
        ProcessDefinitionSeal.capture(definitionFiles, definitionDirectories).also {
            checkDeclarations(declarations)
            check(metadata.all { (file, identity) -> DefinitionDigestCache.metadataOf(file) == identity }) {
                "Build definitions changed while planning; refresh the catalog"
            }
        }
    }

    private val declaredGradleDefinitionSeal = lazy {
        val reports = listOf(BuildDeclarations.Report, BuildDeclarations.Layout)
            .map { buildRoot.resolve(it).canonicalFile }.filter { it in declarationsText }
        val expected = reports.associateWith(::declarationDigest)
        checkDeclarations(expected)
        val base = gradleDefinitionSeal.value
        ProcessDefinitionSeal.capture(base.files + reports, base.directories).also { checkDeclarations(expected) }
    }

    fun npmTask(
        id: String,
        label: String,
        script: String,
        body: String,
        workingDirectory: File,
        targetId: String? = null,
        provenancePath: String,
    ) {
        val taskId = TaskId(id)
        if (bindings.containsKey(taskId)) return
        val definitionFile = File(workingDirectory, "package.json")
        val expandedBody = expandPackageScripts(body, workingDirectory)
        val safety = SafetyPolicy(SafetyClass.UnknownRemoteEffect,
            reason = "Authored package command has no typed kernel effect")
        val words = "$script $expandedBody".lowercase()
        val blockedReason = when {
            Regex("(?:^|[\\s/])gradlew(?:\\.bat)?(?:\\s|$)").containsMatchIn(expandedBody) ->
                "Gradle package alias has no sealed generated binding; use its canonical build node"
            "wrangler deploy" in words || ("deploy" in words && PackageScriptCommands.workspaces(expandedBody).isNotEmpty()) ->
                "Package deployment has no sealed generated binding; use its canonical build node"
            else -> null
        }
        val declarations = listOf(File(root, "package.json"), definitionFile, File(root, "pnpm-workspace.yaml"))
            .filter(File::isFile).distinctBy(File::getCanonicalPath)
            .associate { it.canonicalFile to declarationDigest(it) }
        val definitionSeal = lazy {
            synchronized(this) {
                checkDeclarations(declarations)
                val closure = transitiveDefinitionClosure(definitionFile, workingDirectory, body)
                ProcessDefinitionSeal.capture(closure.files, closure.directories).also {
                    checkDeclarations(declarations)
                    check(sourceText.all { (file, cached) -> file.isFile && DefinitionDigestCache.metadataOf(file) == cached.first }) {
                        "Task sources changed while planning; refresh the catalog"
                    }
                }
            }
        }
        tasks += ToolingTask(
            id = taskId,
            label = label,
            kind = TaskKind.Custom,
            provider = "npm",
            targetId = targetId,
            safety = safety,
            provenance = TaskProvenance("package-json", provenancePath, declarationDigest(definitionFile).take(16)),
            unavailableReason = blockedReason,
            attributes = mapOf("script" to script),
        )
        val packageArgv = packageScriptArgv(workingDirectory, script)
        bindings[taskId] = JvmTaskBinding(
            argv = packageArgv,
            environment = if (File(packageArgv.first()).isAbsolute) mapOf(
                "PATH" to "${File(packageArgv.first()).parent}${File.pathSeparator}${System.getenv("PATH").orEmpty()}",
            ) else emptyMap(),
            workingDirectory = workingDirectory,
            definitionSeal = definitionSeal,
        )
    }

    fun gradleTask(
        id: String,
        label: String,
        gradleTask: String,
        targetId: String?,
        provenancePath: String,
        explicitKind: TaskKind,
        declaration: BuildDeclarations.Target,
    ) {
        val wrapper = File(buildRoot, if (System.getProperty("os.name").startsWith("Windows")) "gradlew.bat" else "gradlew")
        if (!wrapper.isFile) return
        val taskId = TaskId(id)
        if (bindings.containsKey(taskId)) return
        tasks += ToolingTask(
            id = taskId,
            label = label,
            kind = explicitKind,
            provider = "gradle",
            targetId = targetId,
            safety = SafetyPolicy(declaration.safety),
            provenance = TaskProvenance("dependeasy", provenancePath),
            attributes = mapOf("gradleTask" to gradleTask,
                "buildNode" to dev.shibasis.dependeasy.model.BuildModelReader.encode(declaration.node)) + declaration.staleAttributes,
            unavailableReason = declaration.unavailableReason,
            environments = declaration.node.environments.map { it.name }.toSet(),
        )
        bindings[taskId] = JvmTaskBinding(
            argv = listOf(wrapper.absolutePath) + declaration.tasks,
            workingDirectory = buildRoot,
            definitionSeal = declaredGradleDefinitionSeal,
        )
    }

    fun providerStates(): List<ToolingProviderState> {
        val providers = tasks.map { it.provider }.distinct().sorted()
        return providers.map { provider ->
            val available = when (provider) {
                "gradle" -> File(buildRoot, "gradlew").isFile || File(buildRoot, "gradlew.bat").isFile
                "npm" -> true
                else -> false
            }
            ToolingProviderState(
                provider = provider,
                availability = if (available) ProviderAvailability.Available else ProviderAvailability.Unknown,
                detail = if (provider == "npm") "Resolved from package.json; executable checked at run time" else null,
            )
        }
    }

    private data class DefinitionClosure(
        val files: List<File>,
        val directories: List<ProcessDefinitionDirectory>,
    )

    private fun transitiveDefinitionClosure(
        packageFile: File,
        workingDirectory: File,
        body: String,
    ): DefinitionClosure {
        val files = linkedSetOf<File>()
        val directories = linkedSetOf<ProcessDefinitionDirectory>()
        val expandedBody = expandPackageScripts(body, workingDirectory)

        fun addFile(file: File) {
            file.takeIf(File::isFile)?.canonicalFile?.let(files::add)
        }
        fun addDirectory(directory: File, suffixes: Set<String> = emptySet()) {
            directory.takeIf(File::isDirectory)?.let {
                directories += ProcessDefinitionDirectory(it.canonicalFile, suffixes)
            }
        }
        fun resolveLiteral(base: File, path: String): File? {
            if (path.any { it == '$' || it == '{' || it == '}' || it == '*' }) return null
            return File(base, path.trim(' ', '"', '\'')).canonicalFile
        }
        fun addShellClosure(scriptFile: File, visited: MutableSet<File> = mutableSetOf()) {
            val canonical = scriptFile.canonicalFile
            if (!canonical.isFile || !visited.add(canonical)) return
            files += canonical
            val sourceText = text(canonical)
            SOURCE_DEPENDENCY.findAll(sourceText).forEach { match ->
                val raw = match.groupValues[1].trim(' ', '"', '\'')
                val dependency = when {
                    raw.startsWith("${'$'}{SCRIPT_DIR}/") -> canonical.parentFile.resolve(raw.substringAfter("/"))
                    raw.startsWith("${'$'}SCRIPT_DIR/") -> canonical.parentFile.resolve(raw.substringAfter("/"))
                    raw.contains("${'$'}") -> null
                    else -> canonical.parentFile.resolve(raw)
                }
                dependency?.takeIf(File::isFile)?.let { addShellClosure(it, visited) }
            }
            val kubernetes = WorkspaceInfrastructure.kubernetes(root)
            if (canonical.toPath().startsWith(kubernetes.toPath()) && sourceText.contains("kubeconfig")) {
                addFile(kubernetes.resolve("kubeconfig"))
            }
        }

        addFile(packageFile)
        ROOT_DEPENDENCY_FILES.forEach { addFile(File(root, it)) }

        PackageScriptCommands.workspaces(expandedBody).forEach { workspaceReference ->
            resolveWorkspacePackage(workspaceReference)?.let(::addFile)
        }

        LITERAL_DEFINITION_PATH.findAll(expandedBody).forEach { match ->
            resolveLiteral(workingDirectory, match.groupValues[1])?.let { candidate ->
                if (candidate.isFile) {
                    if (candidate.extension in setOf("sh", "zsh")) addShellClosure(candidate) else addFile(candidate)
                }
            }
        }
        TEST_DIRECTORY_PATH.findAll(expandedBody).forEach { match ->
            resolveLiteral(workingDirectory, match.groupValues[1])?.let {
                addDirectory(it, TEST_DEFINITION_SUFFIXES)
            }
        }
        Regex("""(?:^|[;&|'\"]\s*)cd\s+([^;&|]+?)\s*&&\s*([^;&|]+)""")
            .findAll(expandedBody)
            .forEach { match ->
                val nestedDirectory = resolveLiteral(workingDirectory, match.groupValues[1]) ?: return@forEach
                addFile(nestedDirectory.resolve("package.json"))
                LITERAL_DEFINITION_PATH.findAll(match.groupValues[2]).forEach { executable ->
                    resolveLiteral(nestedDirectory, executable.groupValues[1])?.takeIf(File::isFile)?.let { file ->
                        if (file.extension in setOf("sh", "zsh")) addShellClosure(file) else addFile(file)
                    }
                }
            }

        return DefinitionClosure(
            files = files.sortedBy(File::getAbsolutePath),
            directories = directories.sortedBy { it.directory.absolutePath },
        )
    }

    private fun declarationDigest(file: File): String = declarationDigests.getOrPut(file.canonicalFile) {
        sha256(declarationsText.getValue(file.canonicalFile))
    }

    private fun checkDeclarations(expected: Map<File, String>) {
        check(expected.all { (file, digest) -> file.isFile && sha256(file.readText()) == digest }) {
            "Task declarations changed after catalog discovery; refresh the catalog before planning"
        }
    }

    private fun text(file: File): String {
        val canonical = file.canonicalFile
        val metadata = DefinitionDigestCache.metadataOf(canonical)
        sourceText[canonical]?.takeIf { it.first == metadata }?.let { return it.second }
        return canonical.readText().also {
            check(DefinitionDigestCache.metadataOf(canonical) == metadata) { "Task source changed while reading; refresh the catalog" }
            sourceText[canonical] = metadata to it
        }
    }

    private fun parse(file: File): JsonObject? = if (!file.isFile) null else
        runCatching { Json.parseToJsonElement(text(file)).jsonObject }.getOrNull()

    private fun expandPackageScripts(body: String, directory: File): String =
        PackageScriptCommands.expand(body) { reference ->
            val manifest = reference.workspace?.let(::resolveWorkspacePackage)
                ?: File(directory, "package.json")
            parse(manifest)?.stringMap("scripts")?.get(reference.script)
        }

    private fun packageScriptArgv(directory: File, script: String): List<String> {
        val manager = (parse(File(directory, "package.json"))?.string("packageManager")
            ?: parse(File(root, "package.json"))?.string("packageManager"))?.substringBefore('@')
            ?: if (File(root, "pnpm-lock.yaml").isFile) "pnpm" else "npm"
        require(manager in setOf("pnpm", "npm")) { "Unsupported package manager: $manager" }
        val managed = File(root, "build/dependeasy/tools/javascript/bin/${platformExecutable(manager)}")
        val executable = if (managed.isFile && managed.canExecute()) managed.absolutePath else platformExecutable(manager)
        return listOf(executable, "run", script) + if (manager == "npm") listOf("--") else emptyList()
    }

    private fun resolveWorkspacePackage(reference: String): File? {
        runCatching { ExternalFolders(root).resolve(reference, "Workspace package") }.getOrNull()
            ?.resolve("package.json")?.takeIf(File::isFile)?.let { return it }
        return PackageWorkspaces.paths(root, ::text).asSequence()
            .map { File(root, it).resolve("package.json") }
            .filter(File::isFile)
            .firstOrNull { manifest -> parse(manifest)?.string("name") == reference }
    }

    companion object {
        private val ROOT_DEPENDENCY_FILES = listOf(
            "package.json", "package-lock.json", "npm-shrinkwrap.json", "pnpm-lock.yaml", "pnpm-workspace.yaml", ".npmrc", "yarn.lock",
        )
        private val SOURCE_DEPENDENCY = Regex(
            """(?m)^\s*(?:source|\.)\s+([\"']?[^\s;&|]+[\"']?)""",
        )
        private val LITERAL_DEFINITION_PATH = Regex(
            """(?<![A-Za-z0-9_])((?:\.?\.?/)?[A-Za-z0-9_./-]+\.(?:sh|zsh|rb|mjs|js|cjs|ts|json|jsonc|yaml|yml|env|toml|properties))(?=${'$'}|[\s'\";&|])""",
        )
        private val TEST_DIRECTORY_PATH = Regex(
            """(?<![A-Za-z0-9_./-])((?:\.?\.?/)?tests/[A-Za-z0-9_./-]+)(?=${'$'}|[\s'\";&|])""",
        )
        private val SCRIPT_DEFINITION_SUFFIXES = setOf(
            ".sh", ".zsh", ".rb", ".js", ".mjs", ".cjs", ".json", ".yaml", ".yml", ".env",
        )
        private val TEST_DEFINITION_SUFFIXES = setOf(
            ".yaml", ".yml", ".js", ".mjs", ".cjs", ".json", ".env", ".sh", ".zsh", ".feature",
        )
        private val GRADLE_DEFINITION_SUFFIXES = setOf(
            ".gradle", ".gradle.kts", ".toml", ".properties",
        )

    }
}

fun platformExecutable(name: String, osName: String = System.getProperty("os.name")): String =
    if (osName.startsWith("Windows", ignoreCase = true)) "$name.cmd" else name

private fun JsonObject.string(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

private fun JsonObject.stringMap(name: String): Map<String, String> =
    (this[name] as? JsonObject)?.mapNotNull { (key, value) ->
        value.jsonPrimitive.contentOrNull?.let { key to it }
    }?.toMap().orEmpty()

internal fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
