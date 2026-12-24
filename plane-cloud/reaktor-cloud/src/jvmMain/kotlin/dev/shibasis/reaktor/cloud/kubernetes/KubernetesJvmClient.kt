package dev.shibasis.reaktor.cloud.kubernetes

import io.kubernetes.client.PortForward
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.JSON
import io.kubernetes.client.openapi.Pair
import io.kubernetes.client.openapi.apis.AppsV1Api
import io.kubernetes.client.openapi.apis.BatchV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.apis.NetworkingV1Api
import io.kubernetes.client.util.ClientBuilder
import io.kubernetes.client.util.KubeConfig
import io.kubernetes.client.util.WebSockets
import io.kubernetes.client.util.WebSocketStreamHandler
import okhttp3.Dispatcher
import okhttp3.WebSocket
import kotlinx.serialization.json.*
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import dev.shibasis.reaktor.cloud.InfrastructureSession
import dev.shibasis.reaktor.cloud.http.ConfigFile
import dev.shibasis.reaktor.cloud.http.readConfig

/** Cache key identifying a pooled local Kubernetes port-forward listener. */
data class PortForwardKey(
    val kubeconfigPath: String,
    val namespace: String,
    val service: String,
    val port: Int,
)

class KubernetesJvmClient private constructor(kubeconfig: File, private val session: InfrastructureSession, pinned: String?) {
    constructor(kubeconfig: File, session: InfrastructureSession) : this(kubeconfig, session, null)
    internal constructor(kubeconfig: ConfigFile, session: InfrastructureSession) :
        this(kubeconfig.path.toFile(), session, readConfig(kubeconfig) { it })

    private val client = run {
        val canonicalPath = canonicalKubeconfigPath(kubeconfig)
        if (pinned != null) {
            require(pinned.isNotEmpty()) { "Kubernetes configuration is unavailable" }
            val key = ApiClientCacheKey(canonicalPath, 0L, pinned.length.toLong(), sha256Hex(pinned))
            KubernetesConnectionPool.acquireApiClient(key) { buildApiClient(kubeconfig, pinned) }
        } else {
            val version = readKubeconfigVersion(kubeconfig)
            val key = ApiClientCacheKey(canonicalPath, version.lastModifiedMillis, version.lengthBytes)
            KubernetesConnectionPool.acquireApiClient(key) { buildApiClient(kubeconfig, kubeconfig.readText()) }
        }
    }
    private val core = CoreV1Api(client)
    val server: String get() = client.basePath.trimEnd('/')

    fun inspect(namespace: String, action: String, resourceName: String, resourceKind: String = "", resourceUid: String = ""): String {
        require(namespace.matches(Regex("[a-z0-9](?:[a-z0-9.-]{0,61}[a-z0-9])?")))
        if (action != "Inventory") require(resourceName.matches(Regex("[a-z0-9][a-z0-9.-]{0,252}")))
        require(resourceKind.isEmpty() || resourceKind.matches(Regex("[A-Za-z][A-Za-z0-9]{0,63}")))
        require(resourceUid.isEmpty() || resourceUid.matches(Regex("[A-Za-z0-9-]{1,128}")))
        return when (action) {
            "Inventory" -> {
                val resources = mutableListOf<JsonElement>()
                fun append(page: Any, kind: String, apiVersion: String) {
                    resources.addAll(boundedItems(page, 2_000).map { value ->
                        val item = value.jsonObject
                        require(item["kind"]?.jsonPrimitive?.contentOrNull.orEmpty().let { it.isBlank() || it == kind }) {
                            "Kubernetes returned an unexpected resource kind"
                        }
                        JsonObject(item + mapOf("kind" to JsonPrimitive(kind), "apiVersion" to JsonPrimitive(apiVersion)))
                    })
                    require(resources.size <= 2_000) { "Select a smaller namespace; inventory exceeds 2,000 objects" }
                }
                append(core.listNamespacedPod(namespace).limit(2_001).execute(), "Pod", "v1")
                val apps = AppsV1Api(client)
                append(apps.listNamespacedDeployment(namespace).limit(2_001).execute(), "Deployment", "apps/v1")
                append(apps.listNamespacedStatefulSet(namespace).limit(2_001).execute(), "StatefulSet", "apps/v1")
                append(apps.listNamespacedDaemonSet(namespace).limit(2_001).execute(), "DaemonSet", "apps/v1")
                append(core.listNamespacedService(namespace).limit(2_001).execute(), "Service", "v1")
                append(NetworkingV1Api(client).listNamespacedIngress(namespace).limit(2_001).execute(), "Ingress", "networking.k8s.io/v1")
                val batch = BatchV1Api(client)
                append(batch.listNamespacedJob(namespace).limit(2_001).execute(), "Job", "batch/v1")
                append(batch.listNamespacedCronJob(namespace).limit(2_001).execute(), "CronJob", "batch/v1")
                append(core.listNamespacedEndpoints(namespace).limit(2_001).execute(), "Endpoints", "v1")
                val server = java.net.URI(client.basePath)
                buildJsonObject {
                    put("clusterId", "${server.scheme}://${server.host}:${server.port}")
                    put("items", JsonArray(resources))
                }.toString()
            }
            "Events" -> core.listNamespacedEvent(namespace).fieldSelector(buildList {
                add("involvedObject.name=$resourceName")
                if (resourceKind.isNotEmpty()) add("involvedObject.kind=$resourceKind")
                if (resourceUid.isNotEmpty()) add("involvedObject.uid=$resourceUid")
            }.joinToString(","))
                .limit(501).execute().also { boundedItems(it, 500) }.let(JSON::serialize)
            "Logs" -> {
                require(resourceKind.isEmpty() || resourceKind == "Pod") { "Logs require a Pod" }
                val pod = core.readNamespacedPod(resourceName, namespace).execute()
                require(resourceUid.isEmpty() || pod.metadata?.uid == resourceUid) { "Pod was replaced; refresh the inventory before reading logs" }
                val containers = pod.spec?.containers.orEmpty()
                require(containers.size in 1..32) { "Pod must contain between 1 and 32 containers" }
                containers.joinToString("\n") { container ->
                    "[${container.name}]\n" + core.readNamespacedPodLog(resourceName, namespace)
                        .container(container.name).timestamps(true).limitBytes(262_144).tailLines(300).execute()
                }
            }
            else -> error("Unknown Kubernetes read operation")
        }.also { require(it.toByteArray().size <= 8_388_608) { "Kubernetes response exceeds 8 MiB" } }
    }

    fun portForward(namespace: String, service: String, port: Int): KubernetesTunnel {
        val (podName, targetPort) = resolveServiceTargetPod(core, namespace, service, port)
        return session.own(KubernetesTunnel(client, namespace, podName, targetPort))
    }

    fun cluster(): JsonObject {
        val apps = AppsV1Api(client)
        val batch = BatchV1Api(client)
        val lists = listOf<Triple<String, String, () -> Any>>(
            Triple("Node", "v1") { core.listNode().limit(ClusterLimit + 1).execute() },
            Triple("Pod", "v1") { core.listPodForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("Deployment", "apps/v1") { apps.listDeploymentForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("StatefulSet", "apps/v1") { apps.listStatefulSetForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("DaemonSet", "apps/v1") { apps.listDaemonSetForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("ReplicaSet", "apps/v1") { apps.listReplicaSetForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("CronJob", "batch/v1") { batch.listCronJobForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("Job", "batch/v1") { batch.listJobForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("Service", "v1") { core.listServiceForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("PersistentVolumeClaim", "v1") { core.listPersistentVolumeClaimForAllNamespaces().limit(ClusterLimit + 1).execute() },
            Triple("PersistentVolume", "v1") { core.listPersistentVolume().limit(ClusterLimit + 1).execute() },
        )
        val items = lists.flatMap { (kind, apiVersion, read) ->
            boundedItems(read(), ClusterLimit).map { JsonObject(it.jsonObject + mapOf("kind" to JsonPrimitive(kind), "apiVersion" to JsonPrimitive(apiVersion))) }
        }
        return buildJsonObject { put("items", JsonArray(items)) }
    }

    fun events(): JsonObject {
        val items = boundedItems(core.listEventForAllNamespaces().limit(ClusterLimit + 1).execute(), ClusterLimit)
        return buildJsonObject { put("items", JsonArray(items.map { JsonObject(it.jsonObject + mapOf("kind" to JsonPrimitive("Event"), "apiVersion" to JsonPrimitive("v1"))) })) }
    }

    fun metrics(kind: String): JsonElement {
        require(kind in setOf("pods", "nodes"))
        val call = client.buildCall(client.basePath, "/apis/metrics.k8s.io/v1beta1/$kind", "GET", emptyList(), emptyList(), null,
            mutableMapOf("Accept" to "application/json"), mutableMapOf(), mutableMapOf(), arrayOf("BearerToken"), null)
        return call.execute().use { response ->
            check(response.isSuccessful) { "Kubernetes metrics answered HTTP ${response.code}" }
            val body = requireNotNull(response.body).byteStream().readNBytes(8_388_609)
            require(body.size <= 8_388_608) { "Kubernetes metrics exceed 8 MiB" }
            Json.parseToJsonElement(body.toString(Charsets.UTF_8))
        }
    }

    fun request(method: String, path: String, body: String? = null, contentType: String = "application/json"): kotlin.Pair<Int, String> {
        val query = path.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
            .map { Pair(it.substringBefore('='), java.net.URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)) }
        val call = client.buildCall(client.basePath, path.substringBefore('?'), method, query, emptyList(), body?.toByteArray(),
            listOfNotNull("Accept" to "application/json", body?.let { "Content-Type" to contentType }).toMap(mutableMapOf()), mutableMapOf(), mutableMapOf(), arrayOf("BearerToken"), null)
        return call.execute().use { response ->
            val bytes = response.body?.byteStream()?.readNBytes(8_388_609) ?: ByteArray(0)
            require(bytes.size <= 8_388_608) { "Kubernetes answered $method ${path.substringBefore('?')} with more than 8 MiB" }
            response.code to bytes.toString(Charsets.UTF_8)
        }
    }

    fun secret(namespace: String, name: String, key: String, maxBytes: Int = 32_768): ByteArray {
        val secret = core.readNamespacedSecret(name, namespace).execute()
        return requireNotNull(secret.data?.get(key)) { "Selected credential key is unavailable" }
            .also { require(it.size <= maxBytes) { "Credential exceeds size limit" } }
    }

    companion object {
        fun invalidatePortForward(key: PortForwardKey) = KubernetesConnectionPool.invalidatePortForward(key)

        fun invalidatePortForward(kubeconfig: File, namespace: String, service: String, port: Int) =
            KubernetesConnectionPool.invalidatePortForward(
                PortForwardKey(canonicalKubeconfigPath(kubeconfig), namespace, service, port),
            )

        fun closePooledResources() = KubernetesConnectionPool.closeAll()
    }
}

private const val ClusterLimit = 5_000
private const val API_CLIENT_IDLE_TTL_NANOS = 300_000_000_000L
private const val TUNNEL_IDLE_TTL_NANOS = 90_000_000_000L
private const val LAZY_REAP_INTERVAL_NANOS = 15_000_000_000L
private const val REAPER_INTERVAL_SECONDS = 30L
private const val MAX_CONCURRENT_TUNNEL_CONNECTIONS = 32

private data class FileVersion(
    val lastModifiedMillis: Long,
    val lengthBytes: Long,
)

private data class ApiClientCacheKey(
    val canonicalPath: String,
    val lastModifiedMillis: Long,
    val lengthBytes: Long,
    val pinnedHash: String = "",
)

private fun canonicalKubeconfigPath(file: File): String =
    runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

private fun readKubeconfigVersion(kubeconfig: File): FileVersion {
    if (!kubeconfig.isFile || !kubeconfig.canRead()) throw MissingKubeconfig(kubeconfig.path)
    val length = kubeconfig.length()
    require(length in 1..1_048_576) { "Kubernetes configuration is unavailable" }
    return FileVersion(kubeconfig.lastModified(), length)
}

private fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun buildApiClient(kubeconfig: File, content: String): ApiClient {
    require(content.isNotEmpty()) { "Kubernetes configuration is unavailable" }
    val yaml = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any?>>(content)
    val users = yaml["users"] as? List<*> ?: emptyList<Any>()
    require(users.none { entry ->
        val user = (entry as? Map<*, *>)?.get("user") as? Map<*, *>
        user?.containsKey("exec") == true || user?.containsKey("auth-provider") == true
    }) { "This JVM connection requires certificate or token Kubernetes credentials; executable auth plugins are unsupported" }
    val config = KubeConfig.loadKubeConfig(content.reader()).apply { setFile(kubeconfig) }
    val dispatcher = Dispatcher(
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "reaktor-k8s-http").apply { isDaemon = true }
        },
    ).apply {
        maxRequests = 64
        maxRequestsPerHost = 32
    }
    return ClientBuilder.kubeconfig(config).setReadTimeout(Duration.ofSeconds(15)).build().also { api ->
        api.httpClient = api.httpClient.newBuilder()
            .dispatcher(dispatcher)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}

private fun resolveServiceTargetPod(
    core: CoreV1Api,
    namespace: String,
    service: String,
    port: Int,
): kotlin.Pair<String, Int> {
    require(port in 1..65535)
    val spec = requireNotNull(core.readNamespacedService(service, namespace).execute().spec) { "Service has no specification" }
    val servicePort = requireNotNull(spec.ports.orEmpty().singleOrNull { it.port == port && (it.protocol ?: "TCP") == "TCP" }) {
        "Service does not expose the selected TCP port"
    }
    val selector = requireNotNull(spec.selector?.takeIf { it.isNotEmpty() }) { "Service has no pod selector" }
        .toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }
    val pods = core.listNamespacedPod(namespace).labelSelector(selector).limit(101).execute()
    require(pods.items.size <= 100 && pods.metadata?.`continue`.isNullOrBlank()) { "Service selects too many pods" }
    val pod = requireNotNull(pods.items.filter { pod ->
        pod.metadata?.deletionTimestamp == null && pod.status?.phase == "Running" &&
            pod.status?.conditions.orEmpty().any { it.type == "Ready" && it.status == "True" }
    }.minByOrNull { it.metadata?.name.orEmpty() }) { "Service has no ready pod" }
    val target = servicePort.targetPort
    val targetPort = when {
        target == null -> port
        target.isInteger -> target.intValue
        else -> requireNotNull(pod.spec?.containers.orEmpty().flatMap { it.ports.orEmpty() }
            .filter { it.name == target.strValue && (it.protocol ?: "TCP") == "TCP" }
            .map { it.containerPort }.distinct().singleOrNull()) { "Service target port is unavailable on the selected pod" }
    }
    require(targetPort in 1..65535)
    return requireNotNull(pod.metadata?.name) to targetPort
}

/**
 * Thread-safe, idle-TTL-bounded pool for Kubernetes [ApiClient] instances and multiplexed local
 * port-forward listeners. Concurrent callers targeting the same service coalesce onto a single
 * pod resolution and local [ServerSocket] via per-key singleflight locking.
 */
private object KubernetesConnectionPool {
    private class PooledApiClient(
        val apiClient: ApiClient,
        private val lastUsed: AtomicLong = AtomicLong(System.nanoTime()),
    ) {
        val lastUsedNanos: Long get() = lastUsed.get()
        fun touch() = lastUsed.set(System.nanoTime())
    }

    private class PooledTunnel(
        val tunnel: KubernetesTunnel,
        val apiClient: ApiClient,
        val version: FileVersion,
        private val lastUsed: AtomicLong = AtomicLong(System.nanoTime()),
    ) {
        val lastUsedNanos: Long get() = maxOf(lastUsed.get(), tunnel.lastActivityNanos)
        fun touch() = lastUsed.set(System.nanoTime())
    }

    private val apiClients = ConcurrentHashMap<ApiClientCacheKey, PooledApiClient>()
    private val apiClientLocks = ConcurrentHashMap<ApiClientCacheKey, Any>()
    private val tunnels = ConcurrentHashMap<PortForwardKey, PooledTunnel>()
    private val tunnelLocks = ConcurrentHashMap<PortForwardKey, Any>()
    private val lastReapNanos = AtomicLong(System.nanoTime())
    private val reaperStarted = AtomicBoolean(false)

    private fun ensureReaperStarted() {
        if (reaperStarted.compareAndSet(false, true)) {
            val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "reaktor-k8s-pool-reaper").apply { isDaemon = true }
            }
            scheduler.scheduleWithFixedDelay(
                { runCatching { evictExpired() } },
                REAPER_INTERVAL_SECONDS,
                REAPER_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun maybeEvictExpired() {
        val now = System.nanoTime()
        val previous = lastReapNanos.get()
        if (now - previous > LAZY_REAP_INTERVAL_NANOS && lastReapNanos.compareAndSet(previous, now)) {
            evictExpired(now)
        }
    }

    fun acquireApiClient(key: ApiClientCacheKey, create: () -> ApiClient): ApiClient {
        ensureReaperStarted()
        maybeEvictExpired()
        val now = System.nanoTime()
        val existing = apiClients[key]
        if (existing != null && now - existing.lastUsedNanos <= API_CLIENT_IDLE_TTL_NANOS) {
            existing.touch()
            return existing.apiClient
        }
        val lock = apiClientLocks.computeIfAbsent(key) { Any() }
        return synchronized(lock) {
            val current = apiClients[key]
            val checkNow = System.nanoTime()
            if (current != null && checkNow - current.lastUsedNanos <= API_CLIENT_IDLE_TTL_NANOS) {
                current.touch()
                return@synchronized current.apiClient
            }
            if (current != null && apiClients.remove(key, current)) {
                evictApiClientIfUnused(current.apiClient)
            }
            val fresh = create()
            apiClients[key] = PooledApiClient(fresh)
            fresh
        }
    }

    fun acquireLocalPort(service: ClusterService, session: InfrastructureSession): Int {
        ensureReaperStarted()
        maybeEvictExpired()
        // Honour caller session liveness without tying the shared tunnel lifetime to one query.
        session.own(AutoCloseable {})
        require(service.port in 1..65535)
        val kubeconfig = File(service.kubeconfig)
        val version = readKubeconfigVersion(kubeconfig)
        val canonicalPath = canonicalKubeconfigPath(kubeconfig)
        val key = PortForwardKey(canonicalPath, service.namespace, service.service, service.port)

        val existing = tunnels[key]
        if (existing != null && existing.version == version && existing.tunnel.isAlive) {
            existing.touch()
            return existing.tunnel.localPort
        }

        val lock = tunnelLocks.computeIfAbsent(key) { Any() }
        return synchronized(lock) {
            val current = tunnels[key]
            if (current != null) {
                if (current.version == version && current.tunnel.isAlive) {
                    current.touch()
                    return@synchronized current.tunnel.localPort
                }
                if (tunnels.remove(key, current)) {
                    runCatching { current.tunnel.close() }
                }
            }
            val apiKey = ApiClientCacheKey(canonicalPath, version.lastModifiedMillis, version.lengthBytes)
            val apiClient = acquireApiClient(apiKey) { buildApiClient(kubeconfig, kubeconfig.readText()) }
            val (podName, targetPort) = resolveServiceTargetPod(CoreV1Api(apiClient), service.namespace, service.service, service.port)
            val holder = AtomicReference<KubernetesTunnel?>(null)
            val tunnel = KubernetesTunnel(
                client = apiClient,
                namespace = service.namespace,
                pod = podName,
                port = targetPort,
                onForwardFailure = {
                    holder.get()?.let { failed -> invalidatePortForward(key, failed) }
                },
            )
            holder.set(tunnel)
            tunnels[key] = PooledTunnel(tunnel, apiClient, version)
            tunnel.localPort
        }
    }

    fun invalidatePortForward(key: PortForwardKey, expected: KubernetesTunnel? = null) {
        val current = tunnels[key] ?: return
        if (expected != null && current.tunnel !== expected) return
        if (tunnels.remove(key, current)) {
            runCatching { current.tunnel.close() }
        }
    }

    fun closeAll() {
        tunnels.keys.toList().forEach { key ->
            tunnels.remove(key)?.let { runCatching { it.tunnel.close() } }
        }
        apiClients.keys.toList().forEach { key ->
            apiClients.remove(key)?.let { closeApiClientQuietly(it.apiClient) }
        }
    }

    private fun evictExpired(now: Long = System.nanoTime()) {
        tunnels.forEach { (key, entry) ->
            val dead = !entry.tunnel.isAlive
            val idle = entry.tunnel.activeConnectionCount == 0 && now - entry.lastUsedNanos > TUNNEL_IDLE_TTL_NANOS
            if ((dead || idle) && tunnels.remove(key, entry)) {
                runCatching { entry.tunnel.close() }
            }
        }
        apiClients.forEach { (key, entry) ->
            if (now - entry.lastUsedNanos > API_CLIENT_IDLE_TTL_NANOS) {
                val referenced = tunnels.values.any { it.apiClient === entry.apiClient }
                if (!referenced && apiClients.remove(key, entry)) {
                    closeApiClientQuietly(entry.apiClient)
                }
            }
        }
    }

    private fun evictApiClientIfUnused(apiClient: ApiClient) {
        if (tunnels.values.none { it.apiClient === apiClient }) {
            closeApiClientQuietly(apiClient)
        }
    }

    private fun closeApiClientQuietly(apiClient: ApiClient) {
        runCatching { apiClient.httpClient.connectionPool.evictAll() }
        runCatching { apiClient.httpClient.dispatcher.executorService.shutdown() }
        runCatching { apiClient.httpClient.cache?.close() }
    }
}

private fun boundedItems(page: Any, limit: Int): JsonArray {
    val json = Json.parseToJsonElement(JSON.serialize(page)).jsonObject
    val items = requireNotNull(json["items"]?.jsonArray) { "Kubernetes list has no items" }
    require(items.size <= limit && json["metadata"]?.jsonObject?.get("continue")?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
        "Kubernetes list exceeds the $limit object limit"
    }
    return items
}

/**
 * Local TCP forwarder that multiplexes concurrent connections onto per-connection Kubernetes
 * pod port-forward WebSocket streams and cleans up each connection session upon completion.
 */
class KubernetesTunnel internal constructor(
    client: ApiClient,
    namespace: String,
    pod: String,
    port: Int,
    private val onForwardFailure: (() -> Unit)? = null,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val server = ServerSocket(0, MAX_CONCURRENT_TUNNEL_CONNECTIONS, InetAddress.getByName("127.0.0.1"))
    private val activeConnections = ConcurrentHashMap.newKeySet<InfrastructureSession>()
    private val workers = Executors.newVirtualThreadPerTaskExecutor()
    private val capacity = Semaphore(MAX_CONCURRENT_TUNNEL_CONNECTIONS)
    private val lastActivity = AtomicLong(System.nanoTime())
    val localPort: Int get() = server.localPort
    internal val isAlive: Boolean get() = !closed.get() && server.isBound && !server.isClosed
    internal val activeConnectionCount: Int get() = activeConnections.size
    internal val lastActivityNanos: Long get() = lastActivity.get()

    init {
        workers.submit {
            while (!closed.get()) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                lastActivity.set(System.nanoTime())
                if (!capacity.tryAcquire()) { runCatching { socket.close() }; continue }
                val connection = InfrastructureSession()
                try {
                    connection.own(socket)
                    activeConnections.add(connection)
                    if (closed.get()) {
                        activeConnections.remove(connection)
                        connection.close()
                        capacity.release()
                        break
                    }
                    workers.submit {
                        try {
                            val forward = try {
                                openForward(client, namespace, pod, port, connection)
                            } catch (failure: Exception) {
                                if (!closed.get()) onForwardFailure?.invoke()
                                throw failure
                            }
                            workers.submit {
                                try { forward.getInputStream(port).transferTo(socket.getOutputStream()) }
                                catch (_: Exception) { /* The peer may close either half first. */ }
                                finally { connection.close() }
                            }
                            socket.getInputStream().transferTo(forward.getOutboundStream(port))
                        } catch (_: Exception) {
                            // Closing the socket reports stream failure without exposing provider credentials.
                        } finally {
                            lastActivity.set(System.nanoTime())
                            activeConnections.remove(connection)
                            connection.close()
                            capacity.release()
                        }
                    }
                } catch (_: Exception) {
                    activeConnections.remove(connection)
                    connection.close()
                    capacity.release()
                }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { server.close() }
            activeConnections.toList().forEach { connection ->
                activeConnections.remove(connection)
                runCatching { connection.close() }
            }
            workers.shutdownNow()
        }
    }
}

private fun openForward(client: ApiClient, namespace: String, pod: String, port: Int, session: InfrastructureSession): PortForward.PortForwardResult {
    // Own the official handler before the handshake: PortForward.forward only returns after
    // the remote port preface, leaving an interrupted handshake without a closeable result.
    val handler = session.own(object : WebSocketStreamHandler() {
        private var socket: WebSocket? = null
        @Synchronized override fun open(protocol: String, socket: WebSocket) {
            if (isClosed) socket.cancel() else { this.socket = socket; super.open(protocol, socket) }
        }
        @Synchronized override fun close() {
            // The official handler drains its outbound queue before closing. Cancelling first
            // strands queued bytes and makes a successful read wait for the flush timeout.
            try { super.close() } finally { socket?.cancel() }
        }
    })
    val result = session.own(PortForward.PortForwardResult(handler, listOf(port)))
    session.own(handler.getInputStream(0))
    session.own(handler.getInputStream(1))
    WebSockets.stream("/api/v1/namespaces/$namespace/pods/$pod/portforward", "GET",
        listOf(Pair("ports", port.toString())), client, handler)
    handler.waitForInitialized()
    check(handler.error == null && !handler.isClosed) { "Kubernetes port-forward handshake failed" }
    result.init()
    return result
}

fun invalidatePortForward(key: PortForwardKey) = KubernetesConnectionPool.invalidatePortForward(key)

fun ClusterService.localPort(session: InfrastructureSession): Int =
    KubernetesConnectionPool.acquireLocalPort(this, session)
