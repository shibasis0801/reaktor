package dev.shibasis.reaktor.cloud.kubernetes

import dev.shibasis.dependeasy.files.deleteTreeSafely

import dev.shibasis.reaktor.cloud.InfrastructureSession
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*

class KubernetesJvmClientTest {
    @Test fun missingConfigurationNamesOnlyItsPath() {
        val root = Files.createTempDirectory("missing-kube-").toFile()
        val config = root.resolve("absent-config")
        try {
            InfrastructureSession().use { session ->
                val failure = assertFailsWith<MissingKubeconfig> { KubernetesJvmClient(config, session) }
                assertEquals(config.path, failure.path)
                assertContains(requireNotNull(failure.message), config.path)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun eventsRetainKindAndUidAndLogsRejectAReplacedPod() = fixture { server, client, _ ->
        server.enqueue(json("""{"kind":"EventList","items":[]}"""))
        client.inspect("test", "Events", "api", "Deployment", "uid-1")
        assertEquals("involvedObject.name=api,involvedObject.kind=Deployment,involvedObject.uid=uid-1",
            server.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("fieldSelector"))
        server.enqueue(json("""{"kind":"Pod","metadata":{"uid":"replacement"},"spec":{"containers":[{"name":"worker"}]}}"""))
        assertFailsWith<IllegalArgumentException> { client.inspect("test", "Logs", "api", "Pod", "uid-1") }
        assertEquals(2, server.requestCount, "A replaced pod must not receive a log request")
        assertFailsWith<IllegalArgumentException> { client.inspect("test", "Events", "api", "Pod,other", "uid-1") }
    }

    @Test fun typedInventoryPreservesIdentityWhenListItemsOmitKindAndApiVersion() = fixture { server, client, _ ->
        val kinds = listOf("Pod", "Deployment", "StatefulSet", "DaemonSet", "Service", "Ingress", "Job", "CronJob", "Endpoints")
        kinds.forEach { kind ->
            server.enqueue(json("""{"kind":"${kind}List","items":[{"metadata":{"name":"app-server","namespace":"test"}${minimalSpec(kind)}}]}"""))
        }
        val rows = KubernetesInspection.inventory(client.inspect("test", "Inventory", ""))
        assertEquals(kinds.toSet(), rows.map { it.kind }.toSet())
        assertEquals(kinds.size, rows.map { it.key }.distinct().size)
        assertTrue(rows.all { it.clusterId.isNotBlank() && it.apiVersion.isNotBlank() })
    }

    @Test fun serviceTunnelResolvesNamedPortSkipsUnreadyPodsAndTransportsBothWays() = fixture { server, client, session ->
        enqueueService(server, "\"bolt\"")
        server.enqueue(json("""{"kind":"PodList","items":[
            {"metadata":{"name":"a-unready"},"status":{"phase":"Running"}},
            {"metadata":{"name":"b-ready"},"status":{"phase":"Running","conditions":[{"type":"Ready","status":"True"}]},
             "spec":{"containers":[{"name":"db","ports":[{"name":"bolt","containerPort":7687}]}]}}
        ]}"""))
        val closed = CountDownLatch(1)
        server.enqueue(websocket(echoListener(closed)))
        val tunnel = client.portForward("test", "graph", 7000)
        Socket("127.0.0.1", tunnel.localPort).use { socket ->
            socket.soTimeout = 5000
            val payload = "hello through official Kubernetes".toByteArray()
            socket.getOutputStream().write(payload)
            assertContentEquals(payload, socket.getInputStream().readNBytes(payload.size))
            assertEquals("/api/v1/namespaces/test/services/graph", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
            val pods = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("app=graph", pods.requestUrl!!.queryParameter("labelSelector"))
            val forward = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/api/v1/namespaces/test/pods/b-ready/portforward?ports=7687", forward.path)
            assertEquals("Bearer fixture-token", forward.getHeader("Authorization"))
            session.close()
            assertTrue(closed.await(5, TimeUnit.SECONDS), "Operation close must terminate the remote WebSocket")
            assertTrue(runCatching { socket.getInputStream().read() }.getOrDefault(-1) == -1)
        }
        assertFails { Socket("127.0.0.1", tunnel.localPort).close() }
    }

    @Test fun cancellingBeforeRemotePortPrefaceClosesTheWebSocketAndLocalListener() = fixture { server, client, session ->
        enqueueService(server, "7687")
        enqueueReadyPod(server)
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        server.enqueue(websocket(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.countDown() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason); closed.countDown() }
        }))
        val tunnel = client.portForward("test", "graph", 7000)
        Socket("127.0.0.1", tunnel.localPort).use { socket ->
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            session.close()
            assertTrue(closed.await(5, TimeUnit.SECONDS), "Handshake cancellation leaked the upgraded WebSocket")
            socket.soTimeout = 2000
            assertTrue(runCatching { socket.getInputStream().read() }.getOrDefault(-1) == -1)
        }
        assertFails { Socket("127.0.0.1", tunnel.localPort).close() }
    }

    @Test fun serviceTunnelRejectsMissingSelectorUnreadyPodsAndMissingNamedPort() = fixture { server, client, _ ->
        server.enqueue(json("""{"kind":"Service","spec":{"ports":[{"port":7000}]}}"""))
        assertFailsWith<IllegalArgumentException> { client.portForward("test", "graph", 7000) }
        enqueueService(server, "7687")
        server.enqueue(json("""{"kind":"PodList","items":[{"metadata":{"name":"pending"},"status":{"phase":"Pending"}}]}"""))
        assertFailsWith<IllegalArgumentException> { client.portForward("test", "graph", 7000) }
        enqueueService(server, "\"missing\"")
        enqueueReadyPod(server)
        assertFailsWith<IllegalArgumentException> { client.portForward("test", "graph", 7000) }
        enqueueService(server, "7687")
        server.enqueue(json("""{"kind":"PodList","metadata":{"continue":"next"},"items":[]}"""))
        assertFailsWith<IllegalArgumentException> { client.portForward("test", "graph", 7000) }
    }

    @Test fun credentialsAreDecodedOnceAndRedirectsAreNotFollowed() = fixture { server, client, _ ->
        server.enqueue(json("""{"kind":"Secret","data":{"connection":"cHJpdmF0ZQ=="}}"""))
        assertContentEquals("private".toByteArray(), client.secret("test", "inspector", "connection"))
        server.enqueue(json("""{"kind":"Secret","data":{"connection":"cHJpdmF0ZQ=="}}"""))
        assertFailsWith<IllegalArgumentException> { client.secret("test", "inspector", "connection", maxBytes = 3) }
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/redirected")))
        assertFails { client.secret("test", "inspector", "connection") }
        assertEquals(3, server.requestCount)
    }

    @Test fun partialInventoryAndEventsAreRejectedAndLogsHaveServerLimits() = fixture { server, client, _ ->
        server.enqueue(json("""{"kind":"PodList","metadata":{"continue":"next"},"items":[]}"""))
        assertFailsWith<IllegalArgumentException> { client.inspect("test", "Inventory", "") }
        server.enqueue(json("""{"kind":"EventList","metadata":{"continue":"next"},"items":[]}"""))
        assertFailsWith<IllegalArgumentException> { client.inspect("test", "Events", "pod") }
        server.enqueue(json("""{"kind":"Pod","spec":{"containers":[{"name":"worker"}]}}"""))
        server.enqueue(MockResponse().setBody("a log line"))
        assertContains(client.inspect("test", "Logs", "pod"), "[worker]\na log line")
        repeat(3) { server.takeRequest(5, TimeUnit.SECONDS) }
        val log = server.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!
        assertEquals("262144", log.queryParameter("limitBytes"))
        assertEquals("300", log.queryParameter("tailLines"))
        assertEquals("true", log.queryParameter("timestamps"))
        assertEquals("worker", log.queryParameter("container"))
    }

    @Test fun inexactResourceNamesAreRejectedBeforeAnyRequest() = fixture { server, client, _ ->
        for (name in listOf("--all", "api;sh", "api/name", "api\nother")) assertFails { client.inspect("reaktor", "Events", name) }
        assertFails { client.inspect("Reaktor", "Inventory", "") }
        assertEquals(0, server.requestCount)
    }

    @Test fun clusterInventoryNamesEachKindAndMetricsCarryTheBearerToken() = fixture { server, client, _ ->
        val kinds = listOf("Node", "Pod", "Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "CronJob", "Job", "Service", "PersistentVolumeClaim", "PersistentVolume")
        kinds.forEach { kind ->
            server.enqueue(json("""{"kind":"${kind}List","items":[{"metadata":{"name":"${kind.lowercase()}-1","namespace":"reaktor"}${minimalSpec(kind)}}]}"""))
        }
        val inventory = client.cluster()
        assertEquals(kinds, inventory.getValue("items").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content })
        repeat(kinds.size) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        server.enqueue(json("""{"kind":"PodMetricsList","items":[]}"""))
        client.metrics("pods")
        val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/apis/metrics.k8s.io/v1beta1/pods", request.requestUrl!!.encodedPath)
        assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
        assertFails { client.metrics("secrets") }
    }

    @Test fun pooledLocalPortCoalescesConcurrentCallersMultiplexesStreamsAndInvalidatesCleanly() {
        val root = Files.createTempDirectory("pooled-kube-test").toFile()
        MockWebServer().use { server ->
            server.start()
            val config = root.resolve("config").apply {
                writeText(
                    """
                    apiVersion: v1
                    kind: Config
                    current-context: fixture
                    clusters:
                    - name: fixture
                      cluster:
                        server: ${server.url("/")}
                    contexts:
                    - name: fixture
                      context:
                        cluster: fixture
                        user: fixture
                    users:
                    - name: fixture
                      user:
                        token: fixture-token
                    """.trimIndent(),
                )
            }
            val clusterService = object : ClusterService {
                override val kubeconfig: String = config.path
                override val namespace: String = "test"
                override val service: String = "analytics"
                override val port: Int = 7000
            }
            val executor = Executors.newFixedThreadPool(6)
            try {
                enqueueService(server, "7687")
                enqueueReadyPod(server)
                val closedFirst = CountDownLatch(2)
                server.enqueue(websocket(echoListener(closedFirst)))
                server.enqueue(websocket(echoListener(closedFirst)))

                val barrier = CountDownLatch(6)
                val futures = List(6) {
                    executor.submit(
                        Callable {
                            barrier.countDown()
                            assertTrue(barrier.await(5, TimeUnit.SECONDS))
                            InfrastructureSession().use { session -> clusterService.localPort(session) }
                        },
                    )
                }
                val ports = futures.map { it.get(10, TimeUnit.SECONDS) }
                assertEquals(1, ports.distinct().size, "6 concurrent callers must coalesce onto one local port")
                assertEquals(2, server.requestCount, "Singleflight pooling must issue only 1 service + 1 pod lookup")
                val sharedPort = ports.first()

                // Per-query sessions have already closed; the pooled listener must stay alive and multiplex streams.
                val streamFutures = listOf("stream-one", "stream-two").map { message ->
                    executor.submit(
                        Callable {
                            Socket("127.0.0.1", sharedPort).use { socket ->
                                socket.soTimeout = 5000
                                val payload = message.toByteArray()
                                socket.getOutputStream().write(payload)
                                String(socket.getInputStream().readNBytes(payload.size))
                            }
                        },
                    )
                }
                assertEquals(setOf("stream-one", "stream-two"), streamFutures.map { it.get(10, TimeUnit.SECONDS) }.toSet())

                // Explicit invalidation closes the old listener and forces the next acquire to re-resolve.
                KubernetesJvmClient.invalidatePortForward(config, "test", "analytics", 7000)
                assertFails { Socket("127.0.0.1", sharedPort).close() }

                enqueueService(server, "7687")
                enqueueReadyPod(server)
                val nextPort = InfrastructureSession().use { session -> clusterService.localPort(session) }
                assertNotEquals(sharedPort, nextPort)
            } finally {
                executor.shutdownNow()
                KubernetesJvmClient.closePooledResources()
                root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
            }
        }
    }

    private fun enqueueService(server: MockWebServer, target: String) {
        server.enqueue(json("""{"kind":"Service","spec":{"selector":{"app":"graph"},"ports":[{"port":7000,"targetPort":$target}]}}"""))
    }
    private fun enqueueReadyPod(server: MockWebServer) {
        server.enqueue(json("""{"kind":"PodList","items":[{"metadata":{"name":"ready"},"status":{"phase":"Running","conditions":[{"type":"Ready","status":"True"}]}}]}"""))
    }
    private fun minimalSpec(kind: String) = when (kind) {
        "CronJob" -> ",\"spec\":{\"schedule\":\"* * * * *\",\"jobTemplate\":{\"spec\":{\"template\":{\"spec\":{\"containers\":[],\"restartPolicy\":\"Never\"}}}}}"
        "Deployment", "StatefulSet", "DaemonSet" -> ",\"spec\":{\"selector\":{},\"template\":{}}"
        "ReplicaSet" -> ",\"spec\":{\"selector\":{}}"
        else -> ""
    }
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun websocket(listener: WebSocketListener) = MockResponse().withWebSocketUpgrade(listener).setHeader("Sec-WebSocket-Protocol", "v4.channel.k8s.io")
    private fun echoListener(closed: CountDownLatch) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(byteArrayOf(0, 0x07, 0x1e).toByteString()) // Channel zero, port 7687 in little endian.
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { webSocket.send(bytes) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason); closed.countDown() }
    }
    private fun fixture(block: (MockWebServer, KubernetesJvmClient, InfrastructureSession) -> Unit) {
        val root = Files.createTempDirectory("official-kube-test").toFile()
        MockWebServer().use { server ->
            server.start()
            val config = root.resolve("config").apply { writeText("""
                apiVersion: v1
                kind: Config
                current-context: fixture
                clusters:
                - name: fixture
                  cluster:
                    server: ${server.url("/")}
                contexts:
                - name: fixture
                  context:
                    cluster: fixture
                    user: fixture
                users:
                - name: fixture
                  user:
                    token: fixture-token
            """.trimIndent()) }
            try { InfrastructureSession().use { block(server, KubernetesJvmClient(config, it), it) } }
            finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
        }
    }
}
