package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection

object WorkerDeployKernel {
    private val json get() = BuildModelReader.json

    fun plan(spec: WorkerDeploySpec, bundle: File, gitSha: String, runner: String,
        execute: (ProcessExecution) -> String): WorkerDeployPlan {
        val configFile = File(spec.execution.directory).resolve(spec.configuration)
        val configuration = json.parseToJsonElement(configFile.readText()).jsonObject
        require(configuration["name"]?.jsonPrimitive?.content == spec.service.name) { "Configuration does not name the declared service" }
        require(spec.execution.arguments.isEmpty()) { "Worker deploy arguments belong to Wrangler" }
        require(!bundle.exists() || bundle.listFiles().orEmpty().isEmpty()) { "Deploy plan requires an empty bundle directory" }
        val before = active(spec, execute)
        val version = json.parseToJsonElement(execute(Wrangler.version(spec, before))).jsonObject
        require(version.getValue("id").jsonPrimitive.content == before)
        val entry = if (spec.standaloneEntry) standaloneEntry(configuration, configFile.parentFile, bundle) else {
            execute(Wrangler.dryRun(spec, bundle.absolutePath))
            val entryName = File(configuration.getValue("main").jsonPrimitive.content).nameWithoutExtension + ".js"
            bundle.resolve(entryName)
        }
        require(entry.isFile) { "Wrangler did not produce the declared entry bundle" }
        val resources = version.getValue("resources").jsonObject
        val desired = settings(configuration)
        val observed = settings(resources, remote = true)
        val differences = (desired.keys + observed.keys).sorted().mapNotNull { setting ->
            val wanted = desired[setting]?.let { BuildModelReader.digest(canonical(it).toString()) }
            val current = observed[setting]?.let { BuildModelReader.digest(canonical(it).toString()) }
            if (wanted == current) null else ConfigDifference(setting, wanted, current)
        }
        val compared = setOf("compatibility_date", "compatibility_flags", "vars", "services", "kv_namespaces", "r2_buckets", "hyperdrive", "d1_databases")
        val local = setOf("\$schema", "name", "main", "account_id", "build", "tsconfig", "minify", "no_bundle", "rules", "find_additional_modules")
        return WorkerDeployPlan(spec, BuildModelReader.digest(configFile), artifactDigest(bundle, configuration, configFile.parentFile),
            bundle.absolutePath, entry.absolutePath, before, differences, ((configuration.keys - compared - local) + resources["bindings"]?.jsonArray.orEmpty().mapNotNull {
                val binding = it.jsonObject
                val type = binding.getValue("type").jsonPrimitive.content
                if (type in comparedBindings || type == "secret_text") null else "remote-binding:${binding.getValue("name").jsonPrimitive.content}"
            }).sorted(), gitSha, runner)
    }

    private fun standaloneEntry(configuration: JsonObject, directory: File, bundle: File): File {
        require(configuration["no_bundle"] == JsonPrimitive(true) &&
            configuration["find_additional_modules"] in setOf(null, JsonPrimitive(false)) &&
            configuration.keys.none { it in setOf("build", "base_dir", "rules") }) {
            "A standalone entry requires no_bundle and no additional modules or build"
        }
        val main = File(configuration.getValue("main").jsonPrimitive.content)
        require(!main.isAbsolute && main.toPath().none { it.toString() == ".." } && main.extension == "js") {
            "A standalone entry must be a relative JavaScript file inside the Worker directory"
        }
        val source = directory.canonicalFile.resolve(main).normalize()
        require(source.isFile && source == source.canonicalFile) {
            "A standalone Worker entry must be a regular file inside the Worker directory"
        }
        return source.copyTo(bundle.resolve(source.name))
    }

    fun publish(spec: WorkerDeploySpec, root: File, run: String, gitSha: String, runner: String,
        execute: (ProcessExecution) -> String, record: (DeployReceipt) -> Unit): DeployReceipt {
        val planned = plan(spec, root.resolve("${GradleProtocol.PlanDirectory}/deploy/bundles/$run"), gitSha, runner, execute)
        store(root, planned)
        observe(planned, "$run-plan", record)
        return apply(planned, run, execute, record)
    }

    fun apply(plan: WorkerDeployPlan, run: String, execute: (ProcessExecution) -> String,
        record: (DeployReceipt) -> Unit): DeployReceipt {
        require(plan.action == "apply") { "Worker apply requires an apply plan" }
        return change(plan, run, "apply", execute, record) {
            execute(Wrangler.apply(plan.spec, requireNotNull(plan.entry), run))
            val deployed = active(plan.spec, execute)
            val version = json.parseToJsonElement(execute(Wrangler.version(plan.spec, deployed))).jsonObject
            require(version["annotations"]?.jsonObject?.get("workers/message")?.jsonPrimitive?.content == run) { "Active version does not carry this run's message" }
            deployed
        }
    }

    fun verify(plan: WorkerDeployPlan, run: String, execute: (ProcessExecution) -> String,
        record: (DeployReceipt) -> Unit): DeployReceipt = change(plan, run, "verify", execute, record) { plan.previousVersion }

    fun rollbackPlan(spec: WorkerDeploySpec, receipts: List<DeployReceipt>, gitSha: String, runner: String,
        execute: (ProcessExecution) -> String): WorkerDeployPlan {
        val live = active(spec, execute)
        val (latest, previous) = predecessor(spec, receipts, live)
        val configuration = File(spec.execution.directory).resolve(spec.configuration)
        return WorkerDeployPlan(spec, BuildModelReader.digest(configuration), previous.artifactDigest, null, null, live,
            emptyList(), emptyList(), gitSha, runner, "rollback", previous.remoteVersion, latest.run)
    }

    fun predecessor(spec: WorkerDeploySpec, receipts: List<DeployReceipt>, live: String): Pair<DeployReceipt, DeployReceipt> {
        val succeeded = receipts.filter { it.node == spec.node && it.environment == spec.environment && it.result == ReceiptStatus.Succeeded }
            .sortedByDescending { it.finishedAtEpochMillis }
        val latest = requireNotNull(succeeded.firstOrNull { it.remoteVersion == live && it.action == "apply" }) {
            "No recorded apply made the live version active"
        }
        val previous = requireNotNull(succeeded.firstOrNull { it.remoteVersion == latest.rollbackTarget }) {
            "No recorded receipt describes the version before the live one"
        }
        return latest to previous
    }

    fun rollback(plan: WorkerDeployPlan, latest: DeployReceipt, previous: DeployReceipt, run: String,
        execute: (ProcessExecution) -> String, record: (DeployReceipt) -> Unit): DeployReceipt {
        require(plan.action == "rollback" && plan.predecessor == latest.run && plan.rollbackTarget == previous.remoteVersion) {
            "Rollback requires this Worker's reviewed rollback plan"
        }
        listOf(latest, previous).forEach {
            require(it.node == plan.spec.node && it.environment == plan.spec.environment && it.service == plan.spec.service &&
                it.result == ReceiptStatus.Succeeded && it.remoteVersion != null) { "Rollback requires successful receipts for this deployment" }
        }
        require(latest.finishedAtEpochMillis >= previous.finishedAtEpochMillis && latest.run != previous.run)
        require(plan.previousVersion == latest.remoteVersion && latest.rollbackTarget == previous.remoteVersion) { "Rollback receipts do not describe the active version and its predecessor" }
        return change(plan, run, "rollback", execute, record) {
            execute(Wrangler.rollback(plan.spec, requireNotNull(previous.remoteVersion), run))
            active(plan.spec, execute).also { require(it == previous.remoteVersion) { "Rollback version is not active" } }
        }
    }

    fun planFile(root: File, node: NodeId, environment: Environment) = root.resolve(
        "${GradleProtocol.PlanDirectory}/deploy/${BuildModelReader.digest("$node:${environment.name}")}.json")

    fun planFile(root: File, candidateId: String, stage: ReleaseStage, stepPercent: Int? = null) = root.resolve(
        "${GradleProtocol.PlanDirectory}/deploy/candidates/${BuildModelReader.digest("$candidateId:${stage.name}:${stepPercent ?: "full"}")}.json")

    fun activeSplit(spec: WorkerDeploySpec, execute: (ProcessExecution) -> String): DeploymentSplit {
        val deployments = json.parseToJsonElement(execute(Wrangler.deployments(spec))).jsonArray
        val current = if (deployments.size == 1) deployments.single() else deployments.maxByOrNull {
            java.time.Instant.parse(it.jsonObject.getValue("created_on").jsonPrimitive.content)
        }
        val versions = requireNotNull(current?.jsonObject?.get("versions")?.jsonArray) { "No active Cloudflare deployment versions" }
        return DeploymentSplit(versions.map { item ->
            val obj = item.jsonObject
            VersionAllocation(
                versionId = obj.getValue("version_id").jsonPrimitive.content,
                percentage = obj.getValue("percentage").jsonPrimitive.double,
            )
        })
    }

    fun uploadVersion(plan: WorkerDeployPlan, run: String, execute: (ProcessExecution) -> String,
        record: (DeployReceipt) -> Unit): DeployReceipt {
        require(plan.action == "apply" || plan.action == "upload") { "Version upload requires an apply or upload plan" }
        return change(plan, run, "upload-version", execute, record) {
            val output = execute(Wrangler.uploadVersion(plan.spec, requireNotNull(plan.entry), run))
            val versionId = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
                .find(output)?.value ?: error("Wrangler versions upload did not return a version id")
            versionId
        }
    }

    fun planSplit(spec: WorkerDeploySpec, candidateVersion: String, candidatePercent: Int, gitSha: String, runner: String,
        artifactDigest: String, execute: (ProcessExecution) -> String): WorkerDeployPlan {
        require(candidatePercent in 0..100) { "Split percentage must be 0..100" }
        val observed = activeSplit(spec, execute)
        val baseline = observed.allocations.firstOrNull { it.versionId != candidateVersion }?.versionId
            ?: observed.singleFullVersion
            ?: error("Cannot determine baseline version for gradual split")
        val target = when (candidatePercent) {
            0 -> DeploymentSplit(listOf(VersionAllocation(baseline, 100.0)))
            100 -> DeploymentSplit(listOf(VersionAllocation(candidateVersion, 100.0)))
            else -> DeploymentSplit(listOf(
                VersionAllocation(baseline, (100 - candidatePercent).toDouble()),
                VersionAllocation(candidateVersion, candidatePercent.toDouble()),
            ))
        }
        val configFile = File(spec.execution.directory).resolve(spec.configuration)
        return WorkerDeployPlan(
            spec = spec,
            configurationDigest = BuildModelReader.digest(configFile),
            artifactDigest = artifactDigest,
            bundle = null,
            entry = null,
            previousVersion = baseline,
            differences = emptyList(),
            unobservedSettings = emptyList(),
            gitSha = gitSha,
            runner = runner,
            action = if (candidatePercent == 0) "halt-split" else "deploy-split",
            rollbackTarget = baseline,
            previousSplit = observed,
            targetSplit = target,
        )
    }

    fun deploySplit(plan: WorkerDeployPlan, run: String, execute: (ProcessExecution) -> String,
        record: (DeployReceipt) -> Unit): DeployReceipt {
        val expectedBefore = requireNotNull(plan.previousSplit) { "Gradual split requires previousSplit" }
        val target = requireNotNull(plan.targetSplit) { "Gradual split requires targetSplit" }
        require(run.matches(Regex("[A-Za-z0-9_-]{8,128}"))) { "Invalid deploy run identity" }
        val started = System.currentTimeMillis()
        var phase = "precondition"
        var remoteVersion: String? = null
        var failure: Throwable? = null
        try {
            val config = File(plan.spec.execution.directory).resolve(plan.spec.configuration)
            require(BuildModelReader.digest(config) == plan.configurationDigest) { "Configuration changed after planning" }
            val current = activeSplit(plan.spec, execute)
            require(current == expectedBefore) { "Live traffic split changed after planning" }
            phase = plan.action
            execute(Wrangler.deployVersions(plan.spec, target, run))
            val observedAfter = activeSplit(plan.spec, execute)
            require(observedAfter.allocations.toSet() == target.allocations.toSet()) { "Observed split does not match planned target split" }
            remoteVersion = target.allocations.joinToString(",") { "${it.versionId}@${it.percentage.toInt()}%" }
            phase = "complete"
        } catch (error: Exception) { failure = error }
        val receipt = DeployReceipt(
            plan.spec.node, plan.spec.environment, plan.spec.service, run, plan.action, plan.gitSha, plan.runner,
            BuildModelReader.digest(json.encodeToString(plan)), plan.artifactDigest, remoteVersion, plan.rollbackTarget,
            if (failure == null) ReceiptStatus.Succeeded else ReceiptStatus.Failed, phase, started, System.currentTimeMillis(),
            failure = failure?.javaClass?.simpleName,
        )
        record(receipt)
        failure?.let { throw it }
        return receipt
    }

    fun store(root: File, plan: WorkerDeployPlan) = write(planFile(root, plan.spec.node, plan.spec.environment), json.encodeToString(plan))

    fun retained(root: File, node: NodeId, environment: Environment): WorkerDeployPlan =
        json.decodeFromString(planFile(root, node, environment).readText())

    fun record(root: File, receipt: DeployReceipt) {
        require(receipt.run.matches(Regex("[A-Za-z0-9_-]{8,128}"))) { "Invalid deploy run identity" }
        write(root.resolve("${GradleProtocol.ReceiptDirectory}/deploy/${receipt.run}.json"), json.encodeToString(receipt))
    }

    fun receipts(root: File, node: NodeId): List<DeployReceipt> = receipts(root, setOf(node))

    fun receipts(root: File, nodes: Set<NodeId>): List<DeployReceipt> = root.resolve("${GradleProtocol.ReceiptDirectory}/deploy")
        .listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.map { json.decodeFromString<DeployReceipt>(it.readText()) }
        .filter { it.node in nodes }.sortedByDescending { it.finishedAtEpochMillis }

    fun observe(plan: WorkerDeployPlan, run: String, record: (DeployReceipt) -> Unit) {
        val time = System.currentTimeMillis()
        record(DeployReceipt(plan.spec.node, plan.spec.environment, plan.spec.service, run, "observe", plan.gitSha, plan.runner,
            BuildModelReader.digest(json.encodeToString(plan)), plan.artifactDigest, plan.previousVersion, null,
            ReceiptStatus.Succeeded, "observed", time, time))
    }

    internal fun write(file: File, text: String) {
        file.parentFile.mkdirs()
        val pending = java.nio.file.Files.createTempFile(file.parentFile.toPath(), file.name, ".pending")
        try {
            java.nio.file.Files.writeString(pending, text + "\n")
            java.nio.file.Files.move(pending, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { java.nio.file.Files.deleteIfExists(pending) }
    }

    fun verify(probe: HealthProbe): Int {
        val connection = java.net.URI(probe.url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000; connection.readTimeout = 15_000; connection.instanceFollowRedirects = false
        return try { connection.responseCode } finally { connection.disconnect() }
    }

    private fun change(plan: WorkerDeployPlan, run: String, action: String, execute: (ProcessExecution) -> String,
        record: (DeployReceipt) -> Unit, mutate: () -> String): DeployReceipt {
        require(run.matches(Regex("[A-Za-z0-9_-]{8,128}"))) { "Invalid deploy run identity" }
        val started = System.currentTimeMillis()
        var phase = "precondition"
        var remoteVersion: String? = null
        var health: Int? = null
        var failure: Throwable? = null
        try {
            val config = File(plan.spec.execution.directory).resolve(plan.spec.configuration)
            require(BuildModelReader.digest(config) == plan.configurationDigest) { "Configuration changed after planning" }
            if (plan.action != "rollback") require(artifactDigest(File(requireNotNull(plan.bundle)), json.parseToJsonElement(config.readText()).jsonObject,
                config.parentFile) == plan.artifactDigest) { "Bundle or assets changed after planning" }
            require(active(plan.spec, execute) == plan.previousVersion) { "Live version changed after planning" }
            phase = action
            remoteVersion = mutate()
            phase = "verify"
            plan.spec.health?.let { probe -> health = verify(probe); require(health == probe.status) { "Declared health probe failed" } }
            phase = "complete"
        } catch (error: Exception) { failure = error }
        val receipt = DeployReceipt(plan.spec.node, plan.spec.environment, plan.spec.service, run, action, plan.gitSha, plan.runner,
            BuildModelReader.digest(json.encodeToString(plan)), plan.artifactDigest, remoteVersion, plan.previousVersion,
            if (failure == null) ReceiptStatus.Succeeded else ReceiptStatus.Failed, phase, started, System.currentTimeMillis(), health,
            failure?.javaClass?.simpleName)
        record(receipt)
        failure?.let { throw it }
        return receipt
    }

    private fun active(spec: WorkerDeploySpec, execute: (ProcessExecution) -> String): String {
        val deployments = json.parseToJsonElement(execute(Wrangler.deployments(spec))).jsonArray
        val current = if (deployments.size == 1) deployments.single() else deployments.maxByOrNull {
            java.time.Instant.parse(it.jsonObject.getValue("created_on").jsonPrimitive.content)
        }
        val versions = current?.jsonObject?.get("versions")?.jsonArray
        require(versions?.size == 1 && versions.single().jsonObject.getValue("percentage").jsonPrimitive.double == 100.0) { "Deploy requires one observed version at 100% traffic" }
        return versions.single().jsonObject.getValue("version_id").jsonPrimitive.content.also {
            require(it.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid Cloudflare version identity" }
        }
    }

    private fun artifactDigest(bundle: File, config: JsonObject, directory: File): String {
        fun files(root: File) = root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }
            .map { it.relativeTo(root).invariantSeparatorsPath + ":" + BuildModelReader.digest(it) }.toList()
        val bundled = files(bundle)
        require(bundled.isNotEmpty()) { "Deploy bundle is empty" }
        val assets = config["assets"]?.jsonObject?.get("directory")?.jsonPrimitive?.content?.let {
            val root = directory.resolve(it); require(root.isDirectory) { "Declared assets are missing" }; files(root)
        }.orEmpty()
        return BuildModelReader.digest(json.encodeToString(listOf(bundled, assets)))
    }

    private val comparedBindings = setOf("plain_text", "json", "kv_namespace", "r2_bucket", "hyperdrive", "d1", "service")

    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }

    private fun settings(value: JsonObject, remote: Boolean = false): Map<String, JsonElement> {
        val runtime = if (remote) value.getValue("script_runtime").jsonObject else value
        val settings = linkedMapOf<String, JsonElement>()
        listOf("compatibility_date", "compatibility_flags").forEach { key -> runtime[key]?.let { settings[key] = it } }
        settings.putIfAbsent("compatibility_flags", JsonArray(emptyList()))
        if (remote) {
            value["bindings"]?.jsonArray.orEmpty().forEach { item ->
                val binding = item.jsonObject
                val name = binding.getValue("name").jsonPrimitive.content
                if (binding.getValue("type").jsonPrimitive.content !in comparedBindings) return@forEach
                settings["binding:$name"] = serviceDefaults(JsonObject(binding.filterKeys { it !in setOf("name", "hidden") }.toSortedMap()))
            }
        } else {
            value["vars"]?.jsonObject.orEmpty().forEach { (name, text) -> settings["binding:$name"] = buildJsonObject {
                if (text is JsonPrimitive && text.isString) { put("text", text); put("type", "plain_text") }
                else { put("json", text); put("type", "json") }
            } }
            mapOf("kv_namespaces" to "kv_namespace", "r2_buckets" to "r2_bucket", "hyperdrive" to "hyperdrive",
                "d1_databases" to "d1", "services" to "service").forEach { (key, type) ->
                value[key]?.jsonArray.orEmpty().forEach { item ->
                    val binding = item.jsonObject
                    val name = binding.getValue("binding").jsonPrimitive.content
                    settings["binding:$name"] = serviceDefaults(buildJsonObject {
                        val names = when (key) {
                            "d1_databases" -> mapOf("database_id" to "id")
                            "services" -> mapOf("service" to "service", "environment" to "environment", "entrypoint" to "entrypoint")
                            "r2_buckets" -> mapOf("bucket_name" to "bucket_name", "jurisdiction" to "jurisdiction")
                            else -> mapOf("id" to "id")
                        }
                        names.forEach { (source, target) -> binding[source]?.let { put(target, it) } }
                        put("type", type)
                    })
                }
            }
        }
        return settings
    }

    private fun serviceDefaults(binding: JsonObject): JsonObject =
        if (binding["type"] != JsonPrimitive("service") || "environment" in binding) binding
        else JsonObject(binding + ("environment" to JsonPrimitive("production")))
}
