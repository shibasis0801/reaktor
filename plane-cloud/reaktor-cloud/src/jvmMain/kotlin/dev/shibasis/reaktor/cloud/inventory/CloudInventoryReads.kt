package dev.shibasis.reaktor.cloud.inventory

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import dev.shibasis.reaktor.core.framework.lenientJson
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.cloud.cloudflare.CloudflareLogin
import dev.shibasis.reaktor.cloud.cloudflare.CloudflareReader
import dev.shibasis.reaktor.cloud.google.GoogleCloudReader
import dev.shibasis.reaktor.cloud.kubernetes.KubernetesReader

object CloudInventoryReads {
    suspend fun execute(workspace: String, cloudflareAccount: String?, kubeconfig: String?, googleProject: String?): String {
        val readings = read(workspace, cloudflareAccount, kubeconfig, googleProject)
        return lenientJson.encodeToString(ListSerializer(CloudReading.serializer()), readings)
    }

    fun decode(output: String): List<CloudReading> =
        lenientJson.decodeFromString(ListSerializer(CloudReading.serializer()), output)

    suspend fun read(workspace: String, cloudflareAccount: String?, kubeconfig: String?, googleProject: String?): List<CloudReading> =
        read(workspace, cloudflareAccount, kubeconfig, googleProject, System::getenv)

    internal suspend fun read(
        workspace: String,
        cloudflareAccount: String?,
        kubeconfig: String?,
        googleProject: String?,
        environment: (String) -> String?,
    ): List<CloudReading> = coroutineScope {
        val root = File(workspace)
        val inventory = CloudInventory(emptyList(), System::currentTimeMillis)
        val timeout = 150_000L
        val readings = buildList<Deferred<CloudReading?>> {
            cloudflareAccount?.let { account ->
                add(async { inventory.readSafely("cloudflare", TruthClass.Live, timeout) {
                    CloudflareReader(account, CloudflareLogin.forWorkspace(root, environment)).read()
                } })
            }
            googleProject?.let { project ->
                add(async { inventory.readSafely(GoogleCloudReader(project), timeout) })
            }
            kubeconfig?.let { path ->
                add(async { inventory.readSafely(KubernetesReader(File(path)), timeout) })
            }
        }
        readings.awaitAll().filterNotNull()
    }
}
