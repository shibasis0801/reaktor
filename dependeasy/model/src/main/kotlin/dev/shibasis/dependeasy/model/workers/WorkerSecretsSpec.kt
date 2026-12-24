package dev.shibasis.dependeasy.model.workers

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.WorkerDeploySpec
import dev.shibasis.dependeasy.model.Wrangler
import kotlinx.serialization.Serializable

@Serializable
data class WorkerSecretsSpec(val deployment: WorkerDeploySpec, val names: List<String>, val sources: List<String>,
    val retiredNames: List<String> = emptyList()) {
    init {
        require(names.distinct().size == names.size && names.all { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }) {
            "Worker secret names must be unique identifiers"
        }
        require(retiredNames.distinct().size == retiredNames.size && retiredNames.all {
            it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && it !in names
        }) { "Retired Worker secrets must be distinct identifiers outside the desired names" }
        require(sources.distinct().size == sources.size && sources.all {
            (it.startsWith("config/") || it.startsWith(ExternalFolders.RepositoryPrefix)) &&
                '\\' !in it && '\u0000' !in it && it.split('/').none { part -> part == "." || part == ".." || part.isEmpty() }
        }) { "Worker secret sources must name a build config file or an approved repository config file" }
        require(deployment.execution.arguments.isEmpty()) { "Worker secret arguments belong to Wrangler" }
    }
}

@Serializable
data class WorkerSecretsPlan(val spec: WorkerSecretsSpec, val configurationDigest: String,
    val observedNames: List<String>, val missing: List<String>, val extra: List<String>,
    val gitSha: String, val runner: String)
