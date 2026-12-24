package dev.shibasis.reaktor.conductor.cli

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit

class AntigravityApp(
    private val home: File = File(System.getProperty("user.home")),
    private val bundle: File = File("/Applications/Antigravity.app"),
    private val alive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    private val transport: ((Hub, String, JsonObject) -> JsonObject)? = null,
    private val invokeAgentApi: ((Hub, String?, File, List<String>) -> JsonObject)? = null,
) {
    data class Hub(val port: Int, val csrf: String) {
        override fun toString() = "Hub(port=$port)"
    }
    data class Project(val id: String, val folder: String, val writable: Boolean, val git: Boolean = false)
    data class Run(val running: Boolean, val steps: Int, val ended: String?)

    private val http: HttpClient get() = SharedHttp
    @Volatile private var cachedLabels: Pair<Long, Map<String, String>>? = null
    private val server: File get() = bundle.resolve("Contents/Resources/bin/language_server")
    private val daemon: File get() = home.resolve(".gemini/antigravity/daemon")

    val installed: Boolean get() = server.canExecute()

    fun transcript(conversation: String): File =
        home.resolve(".gemini/antigravity/brain/$conversation/.system_generated/logs/transcript.jsonl")

    fun fullTranscript(conversation: String): File =
        home.resolve(".gemini/antigravity/brain/$conversation/.system_generated/logs/transcript_full.jsonl")

    fun cliTranscript(conversation: String): File =
        home.resolve(".gemini/antigravity-cli/brain/$conversation/.system_generated/logs/transcript.jsonl")

    fun cliFullTranscript(conversation: String): File =
        home.resolve(".gemini/antigravity-cli/brain/$conversation/.system_generated/logs/transcript_full.jsonl")

    fun isCliConversation(conversation: String): Boolean =
        cliTranscript(conversation).isFile && !transcript(conversation).isFile

    /** Resolves either the desktop or CLI transcript for [conversation], refusing conflicting dual owners. */
    fun resolveTranscript(conversation: String): File? {
        val desktop = transcript(conversation).takeIf(File::isFile)
        val cli = cliTranscript(conversation).takeIf(File::isFile)
        require(desktop == null || cli == null) {
            "Conflicting desktop and CLI transcripts exist for Antigravity conversation $conversation"
        }
        return desktop ?: cli
    }

    /** Resolves either the desktop or CLI full transcript for [conversation], refusing conflicting dual owners. */
    fun resolveFullTranscript(conversation: String): File? {
        val desktop = fullTranscript(conversation).takeIf(File::isFile)
        val cli = cliFullTranscript(conversation).takeIf(File::isFile)
        require(desktop == null || cli == null) {
            "Conflicting desktop and CLI full transcripts exist for Antigravity conversation $conversation"
        }
        return desktop ?: cli
    }

    fun hub(): Hub? = daemon.listFiles { file -> file.name.startsWith("hub_") && file.name.endsWith(".json") }.orEmpty()
        .mapNotNull { file -> runCatching { file.lastModified() to Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() }
        .filter { (_, data) -> data.long("pid")?.let(alive) == true }
        .maxByOrNull { it.first }?.second
        ?.let { data -> Hub(data.long("httpPort")?.toInt() ?: return null, data.string("csrfToken") ?: return null) }

    suspend fun connect(timeoutMillis: Long = 90_000): Hub {
        hub()?.let { return it }
        check(installed) { "Antigravity is not installed at ${bundle.path}" }
        withContext(Dispatchers.IO) { ProcessBuilder("open", "-g", "-a", bundle.path).start().waitFor(30, TimeUnit.SECONDS) }
        return withTimeoutOrNull(timeoutMillis) {
            var found = hub()
            while (found == null) {
                delay(500)
                found = hub()
            }
            found
        } ?: error("Antigravity did not start its language server within ${timeoutMillis / 1000} seconds")
    }

    fun call(hub: Hub, method: String, body: JsonObject = JsonObject(emptyMap()), timeout: Duration = Duration.ofSeconds(30)): JsonObject {
        transport?.let { return it(hub, method, body) }
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${hub.port}/exa.language_server_pb.LanguageServerService/$method"))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Connect-Protocol-Version", "1")
            .header("x-codeium-csrf-token", hub.csrf)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "Antigravity $method answered ${response.statusCode()}" }
        if (response.body().isBlank()) return JsonObject(emptyMap())
        return runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            ?: error("Antigravity $method returned invalid JSON")
    }

    fun projects(hub: Hub): List<Project> = (call(hub, "ListProjects")["projectIds"] as? JsonArray).orEmpty()
        .mapNotNull { it.jsonPrimitive.contentOrNull }
        .flatMap { id -> projectFolders(id, call(hub, "ReadProject", buildJsonObject { put("id", id) })["project"] as? JsonObject) }

    fun project(hub: Hub, directory: File): Project? = choose(projects(hub), directory.canonicalPath)

    fun start(hub: Hub, project: Project, directory: File, model: String, title: String, prompt: String): String {
        val safeTitle = sanitizeTitle(title)
        val answer = agentapi(hub, project.id, directory, "new-conversation", "--model=$model", "--title=$safeTitle", prompt)
        return conversationId(answer) ?: error("Antigravity started a conversation but named none")
    }

    fun send(hub: Hub, project: Project?, directory: File, conversation: String, text: String, title: String? = null) {
        val args = buildList {
            add("send-message")
            title?.takeIf(String::isNotBlank)?.let { add("--title=${sanitizeTitle(it)}") }
            add(conversation)
            add(text)
        }
        agentapi(hub, project?.id, directory, *args.toTypedArray())
    }

    fun send(hub: Hub, conversation: String, text: String, title: String? = null) {
        val metadata = runCatching { conversationFields(conversationMetadata(hub, conversation)) }.getOrNull()
        val directFolder = metadata?.let(::conversationFolder)?.let(::File)?.takeIf(File::isDirectory)
        val projectId = metadata?.field("projectId")
        val directory = directFolder ?: projectId?.let { id ->
            runCatching { projects(hub) }.getOrDefault(emptyList())
                .filter { it.id == id }
                .mapNotNull { File(it.folder).takeIf(File::isDirectory) }
                .distinctBy { it.canonicalPath }
                .singleOrNull()
        } ?: error("Cannot resolve an existing project folder for Antigravity conversation $conversation; refusing home-directory fallback")
        send(hub, projectId?.let { Project(it, directory.path, writable = true) }, directory, conversation, text, title)
    }

    fun model(hub: Hub, conversation: String): String? {
        val placeholder = planModel(call(hub, "GetConversationMetadata", buildJsonObject { put("conversationId", conversation) })) ?: return null
        return labels(hub)[placeholder] ?: placeholder
    }

    private fun labels(hub: Hub): Map<String, String> {
        val now = System.currentTimeMillis()
        cachedLabels?.takeIf { now - it.first < LabelMillis }?.let { return it.second }
        return modelLabels(call(hub, "GetCascadeModelConfigData")).also { cachedLabels = now to it }
    }

    fun trajectories(hub: Hub): Map<String, JsonObject> =
        (call(hub, "GetAllCascadeTrajectories", timeout = Duration.ofSeconds(4))["trajectorySummaries"] as? JsonObject)
            .orEmpty().mapNotNull { (id, summary) -> (summary as? JsonObject)?.let { id to it } }.toMap()

    internal fun conversationMetadata(hub: Hub, conversation: String): JsonObject =
        call(hub, "GetConversationMetadata", buildJsonObject { put("conversationId", conversation) }, Duration.ofSeconds(3))

    fun run(hub: Hub, conversation: String): Run? =
        runOf((call(hub, "GetAllCascadeTrajectories")["trajectorySummaries"] as? JsonObject)?.get(conversation) as? JsonObject)?.also { run ->
            synchronized(observed) { observed[transcript(conversation).canonicalPath] = ObservedRun(System.currentTimeMillis(), run) }
        }

    fun cancel(hub: Hub, conversation: String) {
        call(hub, "CancelCascadeInvocation", buildJsonObject { put("cascadeId", conversation) })
    }

    private fun agentapi(hub: Hub, project: String?, directory: File, vararg arguments: String): JsonObject {
        invokeAgentApi?.let { invoke ->
            val answer = invoke(hub, project, directory, arguments.toList())
            val detail = answer.string("error")?.trim()?.takeIf(String::isNotBlank)
            if (detail != null) error("Antigravity refused ${arguments.first()}: ${detail.take(400)}")
            return answer
        }
        val timeout = if (arguments.first() == "send-message") 30L else 120L
        val process = ProcessBuilder(listOf(server.path, "agentapi") + arguments).directory(directory).apply {
            environment()["ANTIGRAVITY_LS_ADDRESS"] = "127.0.0.1:${hub.port}"
            environment()["ANTIGRAVITY_CSRF_TOKEN"] = hub.csrf
            project?.let { environment()["ANTIGRAVITY_PROJECT_ID"] = it }
        }.start()
        val standard = StringBuilder()
        val failures = StringBuilder()
        val readers = listOf(
            Thread { standard.append(process.inputStream.bufferedReader().readText()) },
            Thread { failures.append(process.errorStream.bufferedReader().readText()) },
        ).onEach { it.isDaemon = true; it.start() }
        try {
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) error("Antigravity agentapi ${arguments.first()} timed out after $timeout seconds")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        readers.forEach { it.join(5_000) }
        val output = standard.toString()
        val errors = failures.toString()
        val answer = runCatching { Json.parseToJsonElement(output.ifBlank { errors }).jsonObject }
            .getOrElse { error("Antigravity agentapi ${arguments.first()} exited ${process.exitValue()} without valid JSON") }
        val detail = answer.string("error")?.trim()?.takeIf(String::isNotBlank)
        check(process.exitValue() == 0 && detail == null) {
            if (detail != null) "Antigravity refused ${arguments.first()}: ${detail.take(400)}"
            else "Antigravity refused ${arguments.first()}"
        }
        return answer
    }

    companion object {
        private data class ObservedRun(val at: Long, val run: Run)
        private val observed = object : LinkedHashMap<String, ObservedRun>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ObservedRun>) = size > 2048
        }
        internal fun recordedRun(file: File, now: Long): Run? = synchronized(observed) {
            observed[file.canonicalPath]?.takeIf {
                if (it.run.running) dev.shibasis.reaktor.conductor.worklog.WorkLogs.hasGeminiFollower(file) || now - it.at <= HarnessSession.LiveMillis
                else file.lastModified() <= it.at
            }?.run
        }
        private val Uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        internal fun sanitizeTitle(raw: String): String = raw
            .map { ch -> if (Character.isISOControl(ch)) ' ' else ch }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
            .ifBlank { "Untitled session" }

        internal fun choose(projects: List<Project>, path: String): Project? =
            projects.filter { path == it.folder || path.startsWith(it.folder.trimEnd('/') + "/") }
                .sortedWith(compareByDescending<Project> { it.folder.length }.thenByDescending { it.writable }.thenByDescending { it.git })
                .firstOrNull()

        internal fun projectFolders(id: String, project: JsonObject?): List<Project> =
            ((project?.get("projectResources") as? JsonObject)?.get("resources") as? JsonArray).orEmpty()
                .mapNotNull { it as? JsonObject }
                .mapNotNull { resource ->
                    val git = resource["gitFolder"] as? JsonObject
                    val uri = git?.string("folderUri") ?: resource.string("folderUri") ?: return@mapNotNull null
                    if (!uri.startsWith("file:")) return@mapNotNull null
                    Project(id, File(URI(uri)).canonicalPath, git == null || git["allowWrite"]?.jsonPrimitive?.booleanOrNull == true, git != null)
                }

        private val ConversationKeys = listOf("conversationId", "conversation_id", "cascadeId", "cascade_id")

        internal fun conversationId(answer: JsonElement): String? = when (answer) {
            is JsonObject -> ConversationKeys.firstNotNullOfOrNull { key -> (answer[key] as? JsonPrimitive)?.contentOrNull?.takeIf(Uuid::matches) }
                ?: answer.values.firstNotNullOfOrNull(::conversationId)
            is JsonArray -> answer.firstNotNullOfOrNull(::conversationId)
            else -> null
        }

        private const val LabelMillis = 600_000L

        private val ConversationPaths = listOf(
            listOf("response", "conversationMetadata", "metadata"), listOf("conversationMetadata", "metadata"), listOf("metadata"),
        )

        internal fun conversationFields(metadata: JsonObject): JsonObject =
            ConversationPaths.firstNotNullOfOrNull { metadata.path(*it.toTypedArray()) } ?: metadata

        internal fun conversationFolder(
            fields: JsonObject,
            projectsById: Map<String, List<Project>> = emptyMap(),
        ): String? {
            val extracted = extractFolders(fields)
            if (extracted.size == 1) return extracted.single()
            if (extracted.size > 1) return null
            val projectId = fields.field("projectId") ?: return null
            val projectDirs = projectsById[projectId].orEmpty()
                .mapNotNull { nativeFolder(it.folder) }
                .distinctBy { runCatching { File(it).canonicalPath }.getOrDefault(it) }
            return projectDirs.singleOrNull()
        }

        internal fun extractFolders(fields: JsonObject): List<String> {
            val raw = LinkedHashSet<String>()
            fun addFolder(value: String?) {
                val normalized = value?.let(::nativeFolder) ?: return
                raw += runCatching { File(normalized).canonicalPath }.getOrDefault(normalized)
            }
            fun scanObject(obj: JsonObject) {
                addFolder(obj.field("relocatedCwd", "cwd", "folder", "workspaceUri", "workspacePath", "workspaceFolderAbsoluteUri", "folderUri"))
                for (arrayKey in WorkspaceArrayKeys) {
                    val arr = obj[arrayKey] as? JsonArray ?: continue
                    for (entry in arr) {
                        when (entry) {
                            is JsonPrimitive -> addFolder(entry.contentOrNull)
                            is JsonObject -> addFolder(
                                entry.field("workspaceFolderAbsoluteUri", "folderUri", "workspaceUri", "uri", "workspacePath", "path", "folder", "cwd"),
                            )
                            else -> Unit
                        }
                    }
                }
            }
            scanObject(fields)
            (fields["trajectoryMetadata"] as? JsonObject)?.let(::scanObject)
            (fields["metadata"] as? JsonObject)?.let(::scanObject)
            return raw.toList()
        }

        private val WorkspaceArrayKeys = listOf("workspaces", "workspaceFolders", "workspaceUris", "workspaceRoots")

        internal fun planModel(metadata: JsonObject): String? = ConversationPaths.firstNotNullOfOrNull { prefix ->
            metadata.path(*prefix.toTypedArray())?.path("staticConfig", "cascadeConfig", "plannerConfig")?.string("planModel")
        }

        fun variant(label: String): String = antigravityModelNames.entries.firstOrNull { it.value == label }?.key
            ?: label.lowercase().replace(" (", "-").replace(")", "").trim().replace(' ', '-')

        internal fun modelLabels(data: JsonObject): Map<String, String> = (data["clientModelConfigs"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { config ->
                val label = config.string("label") ?: return@mapNotNull null
                val model = (config["modelOrAlias"] as? JsonObject)?.string("model") ?: return@mapNotNull null
                model to label
            }.toMap()

        fun runOf(summary: JsonObject?): Run? = summary?.let {
            Run(
                running = it.string("status") == "CASCADE_RUN_STATUS_RUNNING",
                steps = it.long("stepCount")?.toInt() ?: 0,
                ended = it.string("latestExecutorTerminationReason"),
            )
        }

        private fun JsonObject.path(vararg keys: String): JsonObject? =
            keys.fold(this as JsonObject?) { node, key -> node?.get(key) as? JsonObject }

        private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

        private val SharedHttp: HttpClient by lazy {
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
        }

        private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
    }
}

object AntigravityConversationModels {
    private val known = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun of(conversation: String): String? = known[conversation]
    internal fun remember(conversation: String, model: String?) {
        if (model != null) known[conversation] = model
    }
}
