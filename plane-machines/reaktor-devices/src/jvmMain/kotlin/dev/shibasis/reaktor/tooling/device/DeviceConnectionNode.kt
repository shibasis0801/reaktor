package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.registerProvider
import dev.shibasis.reaktor.tooling.device.connect.AndroidConnect
import dev.shibasis.reaktor.tooling.device.connect.AppleConnect
import dev.shibasis.reaktor.tooling.device.connect.ConnectReport
import dev.shibasis.reaktor.tooling.device.connect.RemoteConnectTransport
import kotlinx.serialization.json.JsonObject

fun interface PhoneConnection {
    suspend fun connect(platform: String, device: String?): JsonObject
}

/**
 * Graph node for physical phone connection verification across iOS (CoreDevice + WDA) and Android (ADB + UIAutomator2).
 * Uses pure JVM execution locally and delegates to [RemoteConnectTransport] when a remote worker prefix is supplied.
 */
class DeviceConnectionNode(
    graph: Graph,
    private val transport: List<String> = emptyList(),
    private val appleConnect: AppleConnect = AppleConnect(),
    private val androidConnect: AndroidConnect = AndroidConnect(),
) : BasicNode(graph) {
    override val label = "Physical phone connection"

    val connect = registerProvider(
        Key("connect"),
        Type.create(PhoneConnection::class),
        PhoneConnection { platform, selected -> connectTyped(platform, selected).toWireJson() },
    )

    suspend fun connectTyped(platform: String, selected: String?): ConnectReport {
        val normalized = platform.trim().lowercase()
        require(normalized in setOf("ios", "android")) { "Choose ios or android" }
        if (transport.isNotEmpty()) {
            return RemoteConnectTransport(transport).connect(normalized, selected)
        }
        return when (normalized) {
            "ios" -> appleConnect.connect(selected)
            else -> androidConnect.connect(selected)
        }
    }
}
