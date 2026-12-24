package dev.shibasis.reaktor.cloud.api

import dev.shibasis.reaktor.cloud.http.CheckoutConfig
import dev.shibasis.reaktor.cloud.http.ConfigFile
import dev.shibasis.reaktor.cloud.http.CredentialName
import dev.shibasis.reaktor.cloud.http.readConfig
import dev.shibasis.dependeasy.model.WorkspaceInfrastructure
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Path as FilePath

@Serializable
data class GrafanaWake(val path: String, val token: CredentialName)

@Serializable
data class GrafanaSite(val url: String, val user: String = "admin", val password: CredentialName? = null, val token: CredentialName? = null,
    val wake: GrafanaWake? = null)

@Serializable
data class KubernetesSite(val kubeconfig: String, @Transient val origin: File? = null,
    @Transient internal val declaration: File? = null, val workspaceKubeconfig: String? = null) {
    internal fun location(workspace: File) = CheckoutConfig.locator(
        if (workspaceKubeconfig != null) WorkspaceInfrastructure.kubernetes(workspace).toPath()
        else origin?.toPath() ?: CheckoutConfig(workspace).workspace,
        workspaceKubeconfig ?: kubeconfig, declaration?.toPath(), "kubernetes.kubeconfig",
    )

    fun kubeconfigFile(workspace: File): File = location(workspace).path.toFile()
}

@Serializable
data class DockerSite(val context: String? = null)

@Serializable
data class CloudDeclarations(
    val grafana: GrafanaSite? = null,
    val kubernetes: KubernetesSite? = null,
    val docker: DockerSite? = null,
    @Transient val source: File? = null,
) {
    companion object {
        const val Path = ".reaktor/cloud.json"
        const val SharedPath = "config/cloud/cloud.json"
        const val OverridePath = ".reaktor/cloud.local.json"
        private val json = Json { ignoreUnknownKeys = true }

        fun of(workspace: File): CloudDeclarations {
            val config = CheckoutConfig(workspace)
            val defaults = shared(config) ?: standalone(config)
            val local = config.local(OverridePath)?.let { load(it, config.workspace) } ?: return defaults ?: CloudDeclarations()
            if (defaults == null) return local
            return defaults.copy(grafana = local.grafana ?: defaults.grafana,
                kubernetes = local.kubernetes ?: defaults.kubernetes, docker = local.docker ?: defaults.docker)
        }

        internal fun shared(config: CheckoutConfig): CloudDeclarations? =
            config.shared(SharedPath)?.let { load(it, checkNotNull(config.sharedRoot)) }

        internal fun standalone(config: CheckoutConfig): CloudDeclarations? =
            if (config.standalone) config.local(Path)?.let { load(it, config.workspace) } else null

        private fun load(file: ConfigFile, origin: FilePath): CloudDeclarations = readConfig(file) { text ->
            val declaration = json.decodeFromString(serializer(), text)
            val root = origin.toFile()
            val source = file.path.toFile()
            fun CredentialName.atOrigin(field: String) = copy(origin = root, declaration = source, field = field)
            declaration.copy(
                grafana = declaration.grafana?.let { site ->
                    site.copy(password = site.password?.atOrigin("grafana.password.file"), token = site.token?.atOrigin("grafana.token.file"),
                        wake = site.wake?.let { it.copy(token = it.token.atOrigin("grafana.wake.token.file")) })
                },
                kubernetes = declaration.kubernetes?.copy(origin = root, declaration = source),
                source = source,
            ).also { CheckoutConfig.selected(file.toString()) }
        }
    }
}
