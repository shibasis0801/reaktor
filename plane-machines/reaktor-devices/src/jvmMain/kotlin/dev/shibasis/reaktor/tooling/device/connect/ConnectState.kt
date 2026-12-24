package dev.shibasis.reaktor.tooling.device.connect

import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
enum class ConnectStage(val label: String) {
    Discover("Discover"),
    Trust("Trust"),
    DeveloperMode("Developer Mode"),
    Tunnel("Tunnel & DDI"),
    Unlock("Unlock"),
    Driver("Automation Driver"),
    Hierarchy("UI Hierarchy"),
    Ready("Ready"),
    Starting("Starting"),
    Blocked("Blocked"),
}

/** Control-state machine for physical phone connection verification and driver readiness. */
object PhoneConnectMachine : StateMachine<ConnectStage>(
    states = ConnectStage.entries,
    entry = setOf(ConnectStage.Discover),
    finals = setOf(ConnectStage.Ready, ConnectStage.Starting, ConnectStage.Blocked),
    name = "PhoneConnectMachine",
) {
    val trusted by move(ConnectStage.Discover, into = ConnectStage.Trust)
    val developer by move(ConnectStage.Trust, into = ConnectStage.DeveloperMode)
    val tunnelled by move(ConnectStage.DeveloperMode, into = ConnectStage.Tunnel)
    val unlocked by move(ConnectStage.Tunnel, into = ConnectStage.Unlock)
    val driving by move(ConnectStage.Unlock, into = ConnectStage.Driver)
    val reading by move(ConnectStage.Driver, into = ConnectStage.Hierarchy)
    val ready by move(ConnectStage.Hierarchy, into = ConnectStage.Ready)
    val starting by move(ConnectStage.Driver, into = ConnectStage.Starting)
    val blocked by move(
        setOf(
            ConnectStage.Discover,
            ConnectStage.Trust,
            ConnectStage.DeveloperMode,
            ConnectStage.Tunnel,
            ConnectStage.Unlock,
            ConnectStage.Driver,
            ConnectStage.Hierarchy,
        ),
        into = ConnectStage.Blocked,
    )
}

@Serializable
data class ConnectCheck(
    val check: String,
    val detail: String,
    val stage: ConnectStage = ConnectStage.Discover,
)

@Serializable
data class AppleWdaRoute(
    val coreDeviceId: String,
    val udid: String,
    val baseUrl: String,
    val mjpegUrl: String? = null,
    val tunnelAddress: String = "",
    val port: Int = 8100,
    val verifiedAtEpochMillis: Long = 0L,
)

@Serializable
sealed interface ConnectReport {
    val platform: String
    val device: String
    val deviceKey: String
    val coreDeviceId: String
    val checks: List<ConnectCheck>
    val detail: String
    val elapsedMillis: Long
    val stage: ConnectStage

    val wireState: String
        get() = when (this) {
            is Connected -> "ready"
            is DriverStarting -> "starting"
            is NeedsAction -> "blocked"
        }

    val ready: Boolean get() = this is Connected

    @Serializable
    data class Connected(
        override val platform: String,
        override val device: String,
        override val deviceKey: String,
        override val coreDeviceId: String = "",
        val route: AppleWdaRoute? = null,
        override val checks: List<ConnectCheck> = emptyList(),
        override val detail: String = "Phone transport, unlock and live UI automation round trip passed.",
        override val elapsedMillis: Long = 0L,
    ) : ConnectReport {
        override val stage: ConnectStage get() = ConnectStage.Ready
    }

    @Serializable
    data class DriverStarting(
        override val platform: String,
        override val device: String,
        override val deviceKey: String,
        override val coreDeviceId: String = "",
        override val checks: List<ConnectCheck> = emptyList(),
        override val detail: String,
        override val elapsedMillis: Long = 0L,
    ) : ConnectReport {
        override val stage: ConnectStage get() = ConnectStage.Starting
    }

    @Serializable
    data class NeedsAction(
        override val platform: String,
        override val device: String,
        override val deviceKey: String,
        override val coreDeviceId: String = "",
        val blockedStage: ConnectStage,
        override val checks: List<ConnectCheck> = emptyList(),
        override val detail: String,
        override val elapsedMillis: Long = 0L,
    ) : ConnectReport {
        override val stage: ConnectStage get() = blockedStage
    }

    /** Wire JSON omits internal tunnel endpoints, XML payloads, passcodes, and raw driver logs. */
    fun toWireJson(): JsonObject = buildJsonObject {
        put("platform", platform)
        put("device", device)
        if (deviceKey.isNotBlank()) put("deviceKey", deviceKey)
        if (coreDeviceId.isNotBlank()) put("coreDeviceId", coreDeviceId)
        put("state", wireState)
        put("stage", stage.name)
        put("ready", ready)
        put("detail", detail)
        put("elapsedMillis", elapsedMillis)
        put(
            "checks",
            JsonArray(
                checks.map { entry ->
                    buildJsonObject {
                        put("check", entry.check)
                        put("stage", entry.stage.name)
                        put("detail", entry.detail)
                    }
                },
            ),
        )
    }
}
