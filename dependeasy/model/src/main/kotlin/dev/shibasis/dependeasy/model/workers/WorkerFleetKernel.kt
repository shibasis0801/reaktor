package dev.shibasis.dependeasy.model.workers

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.Environment
import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.ServiceRef
import dev.shibasis.dependeasy.model.web.WorkerDeployable
import dev.shibasis.dependeasy.model.web.WorkerFleetContract
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Path

object WorkerFleetKernel {
    fun plan(spec: KernelSpec.WorkerFleet, folders: ExternalFolders? = null): WorkerFleetContract {
        fun location(path: String) {
            if (folders != null) folders.resolve(path, "Fleet path") else relative(path)
        }
        require(spec.workers.map { it.ref.name }.distinct().size == spec.workers.size) { "Duplicate fleet worker" }
        val byRef = spec.workers.associateBy { it.ref }
        spec.contract.paths.forEach(::location)
        spec.observability?.let { observation ->
            if (folders != null) {
                folders.resolveSource(observation.resources, "Fleet observability source")
                folders.resolveSource(observation.exporter, "Fleet observability source")
            } else {
                relative(observation.resources)
                relative(observation.exporter)
            }
            require(observation.externalServices.all { it.name.isNotBlank() } &&
                observation.externalServices.distinct().size == observation.externalServices.size) { "Invalid external observation services" }
        }
        require(spec.contract.paths.size == 1)
        val records = spec.workers.map { worker ->
            location(worker.ref.directory)
            require(worker.deployments.isNotEmpty()) { "${worker.ref.name}: declare deployment environments" }
            require(worker.deployments.map { it.environment }.distinct().size == worker.deployments.size) { "${worker.ref.name}: duplicate environment" }
            require(worker.deployments.all { it.environment in spec.delivery.environments }) { "${worker.ref.name}: undeclared fleet environment" }
            require(worker.deployments.any { it.environment == spec.defaultEnvironment }) { "${worker.ref.name}: missing default environment" }
            worker.deployments.forEach { deployment ->
                require(deployment.service.name.isNotBlank()) { "${worker.ref.name}: empty service name" }
                require(deployment.secrets.distinct().size == deployment.secrets.size && deployment.secrets.all {
                    Regex("[A-Za-z_][A-Za-z0-9_]*").matches(it)
                }) { "${worker.ref.name}: invalid or duplicate secret name" }
                require(deployment.serviceClient == null || deployment.serviceClient.isNotBlank()) { "${worker.ref.name}: empty service client" }
                deployment.endpoint?.let { endpoint ->
                    val uri = java.net.URI(endpoint)
                    require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null) { "${worker.ref.name}: invalid endpoint" }
                }
                require(deployment.bindings.map { it.binding }.distinct().size == deployment.bindings.size) { "${worker.ref.name}: duplicate service binding" }
                deployment.bindings.forEach { binding ->
                    require(binding.binding.isNotBlank())
                    if (binding is WorkerServiceBinding.Worker) {
                        val target = requireNotNull(byRef[binding.target]) { "Undeclared service worker: ${binding.target.name}" }
                        require(target.deployments.any { it.environment == deployment.environment }) { "${binding.target.name}: no ${deployment.environment.name} deployment" }
                    }
                }
            }
            relative(worker.configurationDirectory)
            val destination = if (worker.configurationDirectory == ".") worker.ref.directory
                else "${worker.ref.directory}/${worker.configurationDirectory}"
            require(worker.configurationDirectory == "." || folders == null ||
                folders.resolve(destination, "Generated worker configuration directory") ==
                folders.resolve(worker.ref.directory, "Worker directory").resolve(worker.configurationDirectory).normalize()) {
                "Generated worker configuration directory traverses a symbolic link"
            }
            val configurations = worker.deployments.associate { deployment ->
                val path = "$destination/wrangler.dependeasy-${deployment.environment.name}.json"
                if (worker.configurationDirectory != ".") folders?.output(path)
                if (worker.builtEntry != null) folders?.output(WorkerConfigurationLayout.typeConfiguration(path))
                deployment.environment.name to path
            }
            WorkerDeployable(worker.ref.name, worker.node, worker.ref.directory, configurations,
                worker.deployments.associate { it.environment.name to it.service.name }, worker.deployments)
        }
        return WorkerFleetContract(workers = records, defaultEnvironment = spec.defaultEnvironment.name)
    }

    fun configurationOutputs(spec: KernelSpec.WorkerFleet, fleet: WorkerFleetContract): List<String> =
        spec.workers.zip(fleet.workers).flatMap { (worker, record) ->
            val deploy = record.configurations.values
            if (worker.builtEntry == null) deploy else deploy + deploy.map(WorkerConfigurationLayout::typeConfiguration)
        }

    fun configurationSources(spec: KernelSpec.WorkerFleet): List<String> = spec.workers.flatMap { worker ->
        worker.deployments.map { deployment -> "${worker.ref.directory}/" +
            if (deployment.environment == spec.defaultEnvironment) "wrangler.json" else "wrangler.${deployment.environment.name}.json" }
    } + spec.observability?.let { listOf(it.resources, it.exporter) }.orEmpty()

    fun accountConfiguration(spec: KernelSpec.WorkerFleet): String =
        java.io.File(spec.contract.paths.single()).resolveSibling("wrangler.json").invariantSeparatorsPath

    fun observabilityOutputs(spec: KernelSpec.WorkerFleet): List<String> = if (spec.observability == null) emptyList() else
        listOf("cloudflare-resource-scope.json", "cloudflare-json-exporter.yaml").map {
            java.io.File(spec.contract.paths.single()).resolveSibling(it).invariantSeparatorsPath
        }

    fun bindings(spec: KernelSpec.WorkerFleet, worker: FleetWorker, environment: Environment): List<Pair<WorkerServiceBinding, ServiceRef>> {
        val byRef = spec.workers.associateBy { it.ref }
        return worker.deployments.single { it.environment == environment }.bindings.map { binding ->
            binding to when (binding) {
                is WorkerServiceBinding.Worker -> byRef.getValue(binding.target).deployments.single { it.environment == environment }.service
                is WorkerServiceBinding.External -> binding.target
            }
        }
    }

    fun render(spec: KernelSpec.WorkerFleet, configurations: Map<String, String>, folders: ExternalFolders? = null): Map<String, String> {
        val fleet = plan(spec, folders)
        val provider = spec.delivery.cloudflare
        val base = buildJsonObject {
            put("account_id", provider.accountId)
            provider.compatibilityDate?.let { put("compatibility_date", it) }
            put("compatibility_flags", JsonArray(provider.compatibilityFlags.map(::JsonPrimitive)))
            putJsonObject("observability") { put("enabled", provider.observability) }
            if (provider.vars.isNotEmpty()) putJsonObject("vars") {
                provider.vars.forEach { (key, value) -> put(key, value) }
            }
        }
        val outputs = linkedMapOf(accountConfiguration(spec) to (BuildModelReader.json.encodeToString(base) + "\n"))
        val resolved = spec.workers.zip(fleet.workers).map { (worker, record) ->
            val settings = worker.deployments.associate { deployment ->
                val environment = deployment.environment
                val source = "${worker.ref.directory}/" + if (environment == spec.defaultEnvironment) "wrangler.json" else "wrangler.${environment.name}.json"
                val local = Json.parseToJsonElement(configurations.getValue(source)).jsonObject
                check(local["name"]?.jsonPrimitive?.content == deployment.service.name) { "$source: name differs from the Kotlin deployment declaration" }
                val expected = JsonArray(bindings(spec, worker, environment).map { (binding, service) -> buildJsonObject {
                    put("binding", binding.binding); put("service", service.name)
                    binding.entrypoint?.let { put("entrypoint", it) }
                } })
                val config = merge(base, local)
                check(config["services"]?.jsonArray.orEmpty() == expected.toList()) { "$source: service bindings differ from the Kotlin deployment declaration" }
                val path = record.configurations.getValue(environment.name)
                val generated = configuration(config, worker, folders)
                outputs[path] = BuildModelReader.json.encodeToString(generated) + "\n"
                if (worker.builtEntry != null) {
                    val types = configuration(config, worker.copy(builtEntry = null), folders)
                    outputs[WorkerConfigurationLayout.typeConfiguration(path)] = BuildModelReader.json.encodeToString(types) + "\n"
                }
                environment.name to generated
            }
            record.copy(settings = settings)
        }
        outputs[spec.contract.paths.single()] = BuildModelReader.json.encodeToString(fleet.copy(workers = resolved)) + "\n"
        spec.observability?.let { observation ->
            val services = (resolved.flatMap { it.services.values } + observation.externalServices.map { it.name }).distinct().sorted()
            val resources = Json.parseToJsonElement(configurations.getValue(observation.resources)).jsonObject
            require("scriptName" !in resources) { "Worker observation scope comes from the fleet declaration" }
            val template = configurations.getValue(observation.exporter)
            require("@@WORKER_SERVICES@@" in template) { "Worker exporter template is missing its fleet input" }
            val names = JsonArray(services.map(::JsonPrimitive))
            val escaped = JsonPrimitive(names.toString()).toString().removeSurrounding("\"")
            val (scope, exporter) = observabilityOutputs(spec)
            outputs[scope] = BuildModelReader.json.encodeToString(JsonObject(resources + ("scriptName" to names))) + "\n"
            outputs[exporter] = template.replace("@@WORKER_SERVICES@@", escaped)
        }
        return outputs
    }

    private fun configuration(config: JsonObject, worker: FleetWorker, folders: ExternalFolders?): JsonObject {
        if (worker.configurationDirectory == "." && worker.builtEntry == null) return config
        val directory = Path.of(worker.configurationDirectory)
        fun rebase(value: JsonPrimitive): JsonPrimitive {
            val raw = Path.of(value.content)
            require(!raw.isAbsolute) { "A relocated Worker configuration needs relative paths" }
            return JsonPrimitive(directory.relativize(raw).toString().ifEmpty { "." })
        }
        fun fields(value: JsonObject, vararg names: String): JsonObject = JsonObject(value.mapValues { (key, field) ->
            if (key !in names) field else when (field) {
                is JsonArray -> JsonArray(field.map { rebase(it.jsonPrimitive) })
                else -> rebase(field.jsonPrimitive)
            }
        })
        val local = worker.builtEntry?.let { entry ->
            val path = "${worker.ref.directory}/$entry"
            if (folders != null) folders.output(path) else relative(path)
            val rules = config["rules"]?.jsonArray.orEmpty()
            val moduleRules = if (rules.any { it.jsonObject["type"]?.jsonPrimitive?.content == "ESModule" }) {
                rules
            } else {
                rules + buildJsonObject {
                    put("type", "ESModule")
                    putJsonArray("globs") {
                        add("**/*.js")
                        add("**/*.mjs")
                    }
                }
            }
            JsonObject(config + buildJsonObject {
                put("main", entry)
                put("no_bundle", true)
                put("find_additional_modules", true)
                put("base_dir", File(entry).parent ?: ".")
                put("rules", JsonArray(moduleRules))
            })
        } ?: config
        val rebased = fields(local, "$" + "schema", "main", "base_dir", "tsconfig")
        return JsonObject(rebased.mapValues { (key, value) -> when (key) {
            "assets" -> fields(value.jsonObject, "directory")
            "build" -> fields(value.jsonObject, "cwd", "watch_dir")
            else -> value
        } })
    }

    private fun merge(defaults: JsonObject, local: JsonObject): JsonObject = JsonObject(defaults + local.mapValues { (key, value) ->
        if (value is JsonObject) merge(defaults[key] as? JsonObject ?: JsonObject(emptyMap()), value) else value
    })

    private fun relative(path: String) {
        require(path.isNotBlank() && !java.io.File(path).isAbsolute && path.split('/', '\\').none { it == ".." }) { "Fleet path must remain inside the build: $path" }
    }
}
